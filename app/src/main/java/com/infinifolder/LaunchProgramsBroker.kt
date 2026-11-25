package com.infinifolder

import android.app.PendingIntent
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import com.infinifolder.apps.AppCategories
import com.infinifolder.apps.AppsUri
import com.infinifolder.mime.MimeRegistry
import com.infinifolder.model.ProviderResult
import com.infinifolder.model.ResourceEntry
import com.infinifolder.overlay.LauncherFileDrags
import com.infinifolder.shortcut.ShortcutInfo
import com.infinifolder.storage.LinkResolver
import com.infinifolder.storage.StorageRuntime
import com.infinifolder.storage.DiagnosticLog
import com.infinifolder.storage.LocalStorageProvider
import com.infinifolder.viewer.ExternalAppDefaults
import com.infinifolder.viewer.MediaType
import com.infinifolder.viewer.MediaTypeDetector
import com.infinifolder.viewer.ViewerLaunch
import io.github.gretchycat.infiniselect.FileSelectionContract
import io.github.gretchycat.infiniselect.FileShortcut
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Owns the shared Programs tree and install checkpoint for the verified InfiniLaunch caller. */
internal class LaunchProgramsBroker(private val app: Context) {
    private val local by lazy { LocalStorageProvider(app) }
    private val iconResolver by lazy { ResourceIconResolver(app) }
    private val checkpointLock = Any()
    private val workspaceLock = Any()
    private val dockLock = Any()

    private data class InstalledApp(val packageName: String, val label: String, val category: String, val installedAt: Long)
    private data class Notice(val id: String, val packages: List<String>)
    private data class Checkpoint(val cutoff: Long, val pending: Notice?)
    private data class Snapshot(
        val locations: Map<String, Path>,
        val observed: Map<Path, BasicFileAttributes>,
    ) {
        fun checkForChanges() {
            for ((path, before) in observed) {
                val after = attributes(path)
                check(after.isDirectory == before.isDirectory &&
                    after.isRegularFile == before.isRegularFile &&
                    after.fileKey() == before.fileKey() &&
                    after.lastModifiedTime() == before.lastModifiedTime() &&
                    (before.isDirectory || after.size() == before.size())
                ) { "Programs changed during sync. Try again." }
            }
        }
    }

    fun call(args: Bundle): Bundle {
        require(args.getInt("version") == VERSION) { "Unsupported Programs protocol" }
        return try {
            val result = when (args.getString("operation")) {
                "directory" -> directory(args.getString("category"))
                "dock" -> synchronized(dockLock) { dock() }
                "workspace" -> synchronized(workspaceLock) { workspace() }
                "desktop" -> synchronized(workspaceLock) { desktop(create = null, select = null) }
                "desktop-entry-appearance" -> synchronized(workspaceLock) { desktopEntryAppearance(args) }
                "select-desktop" -> synchronized(workspaceLock) {
                    desktop(create = null, select = requireNotNull(args.getString("name")))
                }
                "create-desktop" -> synchronized(workspaceLock) {
                    val name = requireNotNull(args.getString("name"))
                    desktop(create = name, select = name)
                }
                "save-desktop" -> synchronized(workspaceLock) {
                    saveWorkspace(args.getString("expected"), requireNotNull(args.getString("layout")),
                        desktopDirectory(requireNotNull(args.getString("name"))).resolve(DESKTOP_CONFIG))
                }
                "open-desktop-entry" -> openDesktopEntry(args)
                "register-drag-host" -> {
                    val lifetime = requireNotNull(args.getBinder("lifetime"))
                    val callback = args.getBinder("callback")
                    if (callback != null) LauncherFileDrags.attach(lifetime, callback)
                    else LauncherFileDrags.detach(lifetime)
                    Bundle()
                }
                "route-drop" -> routeDrop(args)
                "transfer-desktop-entry" -> transferDesktopEntry(args)
                "drop-desktop-entry" -> synchronized(workspaceLock) { dropDesktopEntry(args) }
                "remove-desktop-entry" -> synchronized(workspaceLock) { removeDesktopEntry(args) }
                "create-desktop-folder" -> synchronized(workspaceLock) {
                    val directory = desktopDirectory(requireNotNull(args.getString("name")))
                    val folder = requireNotNull(args.getString("folder"))
                    requireDesktopName(folder)
                    requireDesktopRoom(directory)
                    try {
                        Files.createDirectory(directory.resolve(folder))
                    } catch (_: FileAlreadyExistsException) {
                        error("An item with this name already exists.")
                    }
                    Bundle()
                }
                "pin-desktop-shortcut" -> synchronized(workspaceLock) {
                    val directory = desktopDirectory(activeDesktop(desktopRoot()))
                    requireDesktopRoom(directory)
                    pinShortcut(args, directory).apply { putString("workspace", directory.fileName.toString()) }
                }
                "remove-desktop-pin" -> synchronized(workspaceLock) {
                    removePin(requireNotNull(args.getString("pin")),
                        desktopDirectory(requireNotNull(args.getString("name"))))
                }
                "pin-shortcut" -> synchronized(dockLock) { pinShortcut(args) }
                "remove-pin" -> synchronized(dockLock) { removePin(requireNotNull(args.getString("pin"))) }
                "save-workspace" -> synchronized(workspaceLock) {
                    saveWorkspace(args.getString("expected"), requireNotNull(args.getString("layout")))
                }
                "sync" -> synchronized(checkpointLock) { sync() }
                "acknowledge" -> synchronized(checkpointLock) { acknowledge(requireNotNull(args.getString("noticeId"))) }
                else -> throw IllegalArgumentException("Unknown Programs operation")
            }
            result.apply { putInt("version", VERSION) }
        } catch (error: Exception) {
            DiagnosticLog.record("launch.programs.failed", args.getString("operation").orEmpty(), error)
            Bundle().apply {
                putInt("version", VERSION)
                putString(
                    "error",
                    if (error is IOException) "InfiniFolder could not read or write the Programs tree. Check storage access and retry."
                    else error.message ?: "InfiniFolder could not open Programs",
                )
            }
        }
    }

    private fun launchRoot(): Path {
        check(local.hasAccess()) {
            "Give InfiniFolder access to shared storage to open Programs."
        }
        val base = local.store.root.toPath().toRealPath()
        return ensureDirectory(ensureDirectory(base.resolve("infini")).resolve("launch"))
    }

    private fun programsRoot() = ensureDirectory(launchRoot().resolve("programs"))

    private fun directory(category: String?): Bundle {
        val root = programsRoot()
        val focus = category?.takeIf(String::isNotEmpty)?.let { existingCategory(root, it) }
        return Bundle().apply {
            putString("uri", local.uriFor((focus ?: root).toFile()).toString())
            if (focus != null) putString("category", root.relativize(focus).toString())
        }
    }

    private fun dock(): Bundle {
        val path = launchRoot().resolve("dock")
        val created = if (Files.notExists(path, NOFOLLOW_LINKS)) {
            try {
                Files.createDirectory(path)
                true
            } catch (_: java.nio.file.FileAlreadyExistsException) {
                false
            }
        } else false
        val directory = ensureDirectory(path)
        val config = directory.resolve(".folder.xml")
        if (Files.notExists(config, NOFOLLOW_LINKS)) {
            try {
                Files.write(
                    config,
                    DEFAULT_DOCK_LAYOUT.toByteArray(Charsets.UTF_8),
                    CREATE_NEW,
                    WRITE,
                )
            } catch (_: java.nio.file.FileAlreadyExistsException) {
                // Preserve a file created in Folder while Home was starting.
            }
        } else if (Files.isRegularFile(config, NOFOLLOW_LINKS)) {
            // Update only the exact template emitted by earlier versions.
            runCatching {
                if (readBounded(config, LEGACY_DOCK_LAYOUT.length) == LEGACY_DOCK_LAYOUT) {
                    replaceSharedFile(
                        config, LEGACY_DOCK_LAYOUT, DEFAULT_DOCK_LAYOUT.toByteArray(Charsets.UTF_8),
                        LEGACY_DOCK_LAYOUT.length, "dock presentation",
                    )
                }
            }.onFailure { DiagnosticLog.record("launch.dock.presentation", "", it) }
        }
        if (created) seedDock(directory)
        return Bundle().apply { putString("uri", local.uriFor(directory.toFile()).toString()) }
    }

    private fun seedDock(directory: Path) {
        val pm = app.packageManager
        val defaults = listOf(
            "Phone" to Intent(Intent.ACTION_DIAL, Uri.parse("tel:")),
            "Browser" to Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com/"))
                .addCategory(Intent.CATEGORY_BROWSABLE),
            "Email" to Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:")),
            "Messages" to Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:")),
            "Camera" to Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA),
            "Settings" to Intent(Settings.ACTION_SETTINGS),
        )
        val used = mutableSetOf<String>()

        fun add(label: String, target: String) {
            if (used.size >= 5 || !used.add(target)) return
            val file = directory.resolve("%02d %s.iflink".format(java.util.Locale.ROOT, used.size, label))
            val link = FileShortcut(AppsUri.appUri(target, "").toString(), label)
            Files.write(file, link.encode().toByteArray(Charsets.UTF_8), CREATE_NEW, WRITE)
        }

        @Suppress("DEPRECATION")
        for ((label, intent) in defaults) {
            val preferred = pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            val available = pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            val target = (listOfNotNull(preferred) + available).firstNotNullOfOrNull { match ->
                val info = match.activityInfo ?: return@firstNotNullOfOrNull null
                info.packageName.takeIf {
                    it != "android" && it !in used && info.enabled && info.exported &&
                        pm.getLaunchIntentForPackage(it) != null
                }
            }
            if (target != null) add(label, target)
        }
        add("Files", app.packageName)
    }

    fun openSelection(source: Uri, mime: String): Bundle {
        val edit = mime == EDIT_DIRECTORY
        val target = if (edit) source else resolveOpenTarget(source)
        return Bundle().apply {
            putInt("version", VERSION)
            when {
                !edit && AppsUri.isAppUri(target) -> {
                    putString("package", requireNotNull(AppsUri.getPackageName(target)))
                }
                !edit && target.scheme == PIN_SCHEME && target.authority == "shortcut" -> {
                    requirePinnedShortcut(target)
                    putString("shortcutPackage", target.pathSegments[0])
                    putString("shortcutId", target.pathSegments[1])
                }
                else -> {
                    val intent = if (edit) {
                        Intent(app, MainActivity::class.java)
                            .setAction(MainActivity.ACTION_HOME_ITEM_IN_APP)
                            .setData(source)
                            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    } else HomeItemActivity.intent(app, source)
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    putParcelable("launch", pendingLaunch(intent))
                }
            }
        }
    }

    private fun pendingLaunch(intent: Intent): PendingIntent = PendingIntent.getActivity(
        app,
        launchRequest.incrementAndGet(),
        intent,
        PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun requirePinnedShortcut(target: Uri) {
        val path = target.pathSegments
        val pin = target.getQueryParameter("pin")
        require(target.scheme == PIN_SCHEME && target.authority == "shortcut" && path.size == 2 &&
            path[0].matches(Regex("[A-Za-z0-9_.]{1,255}")) && path[1].length in 1..512 &&
            pin != null && runCatching { UUID.fromString(pin).toString() == pin }.getOrDefault(false)
        ) { "Invalid pinned shortcut" }

        val roots = listOf(desktopRoot(), launchRoot().resolve("dock"))
        var inspected = 0
        val suffix = " $pin.iflink"
        for (root in roots) {
            if (!Files.isDirectory(root, NOFOLLOW_LINKS)) continue
            Files.walk(root, MAX_TREE_DEPTH).use { paths ->
                val iterator = paths.iterator()
                while (iterator.hasNext()) {
                    val file = iterator.next()
                    inspected++
                    check(inspected <= MAX_TREE_ENTRIES) { "Shortcut lookup exceeded its directory limit" }
                    if (file.fileName.toString().endsWith(suffix, ignoreCase = true) &&
                        Files.isRegularFile(file, NOFOLLOW_LINKS)
                    ) {
                        val shortcut = runCatching {
                            readBounded(file, FileShortcut.MAX_BYTES)?.let(ShortcutInfo::fromJson)
                        }.getOrNull()
                        if (shortcut?.targetUri == target.toString()) return
                    }
                }
            }
        }
        error("This Android shortcut is no longer pinned in InfiniLaunch.")
    }

    private fun resolveOpenTarget(source: Uri): Uri {
        if (AppsUri.isAppUri(source) || source.scheme == PIN_SCHEME) return source
        val provider = StorageRuntime.get(app).provider
        val ref = provider.refForUri(source) ?: return source
        val entry = (provider.stat(ref) as? ProviderResult.Success)?.value ?: return source
        if (LinkResolver.kind(entry.metadata) == null) return source
        return when (val result = LinkResolver.resolve(provider, entry)) {
            is ProviderResult.Success -> result.value.uri
            is ProviderResult.Failure -> throw IllegalArgumentException(result.message, result.cause)
            is ProviderResult.Unsupported -> error("This link cannot be opened")
        }
    }

    private fun pinShortcut(args: Bundle, desktop: Path? = null): Bundle {
        val packageName = requireNotNull(args.getString("package"))
        val shortcutId = requireNotNull(args.getString("shortcutId"))
        val label = requireNotNull(args.getString("label"))
        val icon = args.getString("icon")
        require(packageName.matches(Regex("[A-Za-z0-9_.]{1,255}")) && shortcutId.length in 1..512 &&
            label.length in 1..200 && (icon?.length ?: 0) <= 48 * 1024
        ) { "Invalid pinned shortcut" }
        val path = desktop ?: run {
            dock()
            ensureDirectory(launchRoot().resolve("dock"))
        }
        val pin = UUID.randomUUID().toString()
        val target = Uri.Builder().scheme(PIN_SCHEME).authority("shortcut")
            .appendPath(packageName).appendPath(shortcutId).appendQueryParameter("pin", pin).build()
        val shortcut = ShortcutInfo(target.toString(), displayNameOverride = label, iconBase64 = icon)
        val safeLabel = label.filter { it.isLetterOrDigit() || it == ' ' || it == '-' }.trim().take(38).ifBlank { "Shortcut" }
        val name = "90 $safeLabel $pin.iflink"
        Files.write(path.resolve(name), shortcut.toJson().toByteArray(Charsets.UTF_8), CREATE_NEW, WRITE)
        return Bundle().apply { putString("pin", "$pin/$name") }
    }

    private fun removePin(reference: String, desktop: Path? = null): Bundle {
        val (pin, name) = reference.split('/', limit = 2).also { require(it.size == 2) }
        require(UUID.fromString(pin).toString() == pin && !name.contains('/') && name.endsWith(" $pin.iflink"))
        val path = (desktop ?: ensureDirectory(launchRoot().resolve("dock"))).resolve(name)
        if (Files.isRegularFile(path, NOFOLLOW_LINKS)) {
            val link = readBounded(path, FileShortcut.MAX_BYTES)?.let(FileShortcut::decode)
            val uri = link?.targetUri?.let(Uri::parse)
            if (uri?.scheme == PIN_SCHEME && uri.getQueryParameter("pin") == pin) Files.deleteIfExists(path)
        }
        return Bundle()
    }

    private fun workspacePath(): Path = ensureDirectory(launchRoot().resolve("workspaces")).resolve("layout.json")

    private fun workspace(): Bundle = Bundle().apply {
        putString("layout", readSharedFile(workspacePath(), MAX_LAYOUT_BYTES, "workspace layout"))
    }

    private fun desktopRoot(): Path {
        check(local.hasAccess()) { "Give InfiniFolder access to shared storage to open the desktop." }
        return ensureDirectory(ensureDirectory(local.store.root.toPath().toRealPath().resolve("infini")).resolve("desktop"))
    }

    private fun requireDesktopName(name: String) {
        require(name.isNotBlank() && name.length <= 120 && !name.startsWith('.') &&
            '/' !in name && name.none { it.isISOControl() }) { "Invalid workspace name" }
    }

    private fun desktopDirectory(name: String): Path {
        requireDesktopName(name)
        val path = desktopRoot().resolve(name)
        if (name == DEFAULT_DESKTOP && Files.notExists(path, NOFOLLOW_LINKS)) ensureDirectory(path)
        check(Files.isDirectory(path, NOFOLLOW_LINKS) && path.toRealPath() == path) {
            "Workspace is unavailable"
        }
        return path
    }

    private fun activeDesktop(root: Path): String {
        val active = readSharedFile(root.resolve(".active"), 1024, "active workspace")
        return active?.takeIf { name ->
            runCatching { requireDesktopName(name); Files.isDirectory(root.resolve(name), NOFOLLOW_LINKS) }
                .getOrDefault(false)
        } ?: DEFAULT_DESKTOP
    }

    private fun desktop(create: String?, select: String?): Bundle {
        val root = desktopRoot()
        if (create != null) {
            requireDesktopName(create)
            Files.createDirectory(root.resolve(create))
        }
        val name = select ?: activeDesktop(root)
        val directory = desktopDirectory(name)
        val path = directory.resolve(DESKTOP_CONFIG)
        var layout = readSharedFile(path, MAX_LAYOUT_BYTES, "desktop settings")
        if (layout == null && name == DEFAULT_DESKTOP) {
            val oldPath = launchRoot().resolve("workspaces").resolve("layout.json")
            if (Files.isRegularFile(oldPath, NOFOLLOW_LINKS)) {
                layout = readSharedFile(oldPath, MAX_LAYOUT_BYTES, "legacy workspace")
            }
        }
        if (Files.notExists(path, NOFOLLOW_LINKS)) {
            if (layout == null) {
                val widgets = JSONArray()
                if (name == DEFAULT_DESKTOP) {
                    widgets.put(JSONObject().put("type", "programs").put("column", 3).put("row", 3).put("width", 3).put("height", 2))
                    widgets.put(JSONObject().put("type", "clock").put("column", 3).put("row", 0).put("width", 3).put("height", 1))
                }
                layout = JSONObject().put("version", 1)
                    .put("grid", JSONObject().put("columns", 6).put("rows", 5)).put("widgets", widgets).toString()
            }
            replaceSharedFile(path, null, layout.toByteArray(Charsets.UTF_8), MAX_LAYOUT_BYTES, "desktop settings")
        }
        val names = Files.newDirectoryStream(root).use { entries ->
            entries.filter { candidate ->
                runCatching { requireDesktopName(candidate.fileName.toString()) }.isSuccess &&
                    Files.isDirectory(candidate, NOFOLLOW_LINKS)
            }.map { it.fileName.toString() }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it })
        }
        val files = Files.newDirectoryStream(directory).use { entries ->
            entries.asSequence().filter(::isDesktopEntry).take(MAX_DESKTOP_ENTRIES + 1).toList()
                .sortedBy { it.fileName.toString().lowercase(java.util.Locale.ROOT) }
        }
        require(files.size <= MAX_DESKTOP_ENTRIES) { "This desktop has more than $MAX_DESKTOP_ENTRIES items." }
        val launchers = files.map { file ->
            val filename = file.fileName.toString()
            val link = if (filename.endsWith(".iflink", ignoreCase = true) && Files.isRegularFile(file, NOFOLLOW_LINKS))
                runCatching { readBounded(file, FileShortcut.MAX_BYTES)?.let(ShortcutInfo::fromJson) }.getOrNull()
            else null
            val target = link?.targetUri?.let(Uri::parse)
            val pkg = when {
                target == null -> null
                AppsUri.isAppUri(target) -> AppsUri.getPackageName(target)
                target.scheme == PIN_SCHEME && target.authority == "shortcut" -> target.pathSegments.firstOrNull()
                else -> null
            }
            Bundle().apply {
                putString("name", filename)
                putString("label", link?.displayNameOverride?.take(200)?.takeIf(String::isNotBlank) ?: filename)
                putString("mime", com.infinifolder.mime.MimeRegistry.guess(filename))
                putBoolean("folder", Files.isDirectory(file, NOFOLLOW_LINKS) || link?.targetIsDirectory == true)
                putString("package", pkg)
                if (target?.scheme == PIN_SCHEME) putString("shortcutId", target.pathSegments.getOrNull(1))
            }
        }
        if (select != null) {
            val activeFile = root.resolve(".active")
            val previous = readSharedFile(activeFile, 1024, "active workspace")
            if (previous != name) replaceSharedFile(activeFile, previous, name.toByteArray(Charsets.UTF_8),
                1024, "active workspace")
        }
        return Bundle().apply {
            putString("name", name)
            putString("layout", layout)
            putStringArrayList("workspaces", ArrayList(names))
            putParcelableArrayList("launchers", ArrayList(launchers))
        }
    }

    /** Uses the same resource resolver that InfiniFolder's file cards use. */
    private fun desktopEntryAppearance(args: Bundle): Bundle {
        val directory = desktopDirectory(requireNotNull(args.getString("name")))
        val path = desktopChild(directory, requireNotNull(args.getString("entry")))
        val size = args.getInt("iconSize")
        require(size in 16..512) { "Invalid desktop icon size" }
        val uri = local.uriFor(path.toFile())
        val provider = StorageRuntime.get(app).provider
        val ref = provider.refForUri(uri) ?: error("InfiniFolder cannot resolve this desktop item")
        val entry = when (val result = provider.stat(ref)) {
            is ProviderResult.Success -> result.value
            is ProviderResult.Failure -> throw IOException(result.message, result.cause)
            is ProviderResult.Unsupported -> error("InfiniFolder cannot read this desktop item")
        }
        val appearance = iconResolver.resolve(entry, size)
        val original = appearance.bitmap
        val transportLimit = minOf(size, MAX_DESKTOP_ICON_PX)
        val icon = original?.let { bitmap ->
            val longest = maxOf(bitmap.width, bitmap.height)
            if (longest <= transportLimit) bitmap
            else android.graphics.Bitmap.createScaledBitmap(bitmap,
                maxOf(1, bitmap.width * transportLimit / longest),
                maxOf(1, bitmap.height * transportLimit / longest), true)
        }
        DiagnosticLog.record("launch.desktop-appearance",
            "name=${entry.metadata.name} result=${appearance.source} bitmap=${original != null} " +
                "sourcePx=${original?.width ?: 0}x${original?.height ?: 0} " +
                "sentPx=${icon?.width ?: 0}x${icon?.height ?: 0}")
        return Bundle().apply {
            putString("label", appearance.label)
            putString("fallback", appearance.fallback)
            putString("mime", appearance.mimeType.ifBlank { entry.metadata.mimeType })
            putBoolean("folder", appearance.directory)
            icon?.let { putParcelable("icon", it) }
        }
    }

    private fun requireDesktopRoom(directory: Path) {
        val count = Files.newDirectoryStream(directory).use { entries ->
            entries.asSequence().filter(::isDesktopEntry).take(MAX_DESKTOP_ENTRIES).count()
        }
        check(count < MAX_DESKTOP_ENTRIES) { "This desktop has reached its launcher limit." }
    }

    private fun isDesktopEntry(file: Path): Boolean {
        val name = file.fileName.toString()
        return name != DESKTOP_CONFIG && name != ".desktop.xml" &&
            !(name.startsWith(".infinilaunch-") && name.endsWith(".tmp")) &&
            (Files.isDirectory(file, NOFOLLOW_LINKS) ||
                Files.isRegularFile(file, NOFOLLOW_LINKS) || Files.isSymbolicLink(file))
    }

    private fun openDesktopEntry(args: Bundle): Bundle {
        val directory = desktopDirectory(requireNotNull(args.getString("name")))
        val filename = args.getString("entry")
        if (filename == null) return openSelection(local.uriFor(directory.toFile()), EDIT_DIRECTORY)
        val entryPath = desktopChild(directory, filename)
        val source = local.uriFor(entryPath.toFile())
        val target = resolveOpenTarget(source)
        if (AppsUri.isAppUri(target) || (target.scheme == PIN_SCHEME && target.authority == "shortcut")) {
            return openSelection(source, "")
        }

        val provider = StorageRuntime.get(app).provider
        val ref = provider.refForUri(target) ?: return openSelection(source, "")
        val resource = when (val result = provider.stat(ref)) {
            is ProviderResult.Success -> result.value
            is ProviderResult.Failure -> throw IOException(result.message, result.cause)
            is ProviderResult.Unsupported -> return openSelection(source, "")
        }
        // Directories and directory shortcuts keep Folder's floating-window behavior.
        if (resource.metadata.isDirectory) return openSelection(source, "")
        return launchDesktopFile(resource)
    }

    /** Open a desktop file in its viewer without first displaying Folder's browser. */
    private fun launchDesktopFile(entry: ResourceEntry): Bundle {
        val name = entry.metadata.name
        val mime = MimeRegistry.effective(name, entry.metadata.mimeType)
        val defaults = ExternalAppDefaults(app)
        val sourceKey = ExternalAppDefaults.sourceKey(entry.ref)
        val savedChoices = defaults.candidates(Intent.ACTION_VIEW, sourceKey, mime, name)
        var preferred = defaults.openPreference(entry.ref, mime, name)

        if (savedChoices.isNotEmpty() && preferred == null) {
            // Keep the existing stale-default recovery flow for an app the user
            // selected previously but that is no longer installed or available.
            return openSelection(entry.uri, mime)
        }
        if (preferred != null && preferred.packageName != app.packageName) {
            return externalFileLaunch(entry, mime, preferred)
        }

        if (savedChoices.isEmpty()) {
            // InfiniPlay intentionally accepts any MIME type. Route only its
            // documented game formats here so ordinary documents never go to it.
            if (isInfiniPlayFile(entry)) {
                installedInfiniPlayComponent()?.let { return externalFileLaunch(entry, mime, it) }
            }
            CompanionViewerDefaults.ensureForEntry(app, defaults, entry.ref, name, mime)
            preferred = defaults.openPreference(entry.ref, mime, name)
            if (preferred != null && preferred.packageName != app.packageName) {
                return externalFileLaunch(entry, mime, preferred)
            }
        }

        // Match Folder's normal open order: when it owns a viewer for this
        // resource, use it before consulting unrelated Android VIEW handlers.
        val type = MediaTypeDetector.detect(name, mime)
        val hasFolderViewer = type !in setOf(MediaType.AUDIO, MediaType.VIDEO) &&
            !CompanionViewerDefaults.isScribeType(type)
        val internal = if (hasFolderViewer) ViewerLaunch.intentForResource(app, entry) else null
        if (internal != null) return activityLaunch(internal.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))

        if (preferred == null) {
            val relay = registerDesktopFile(entry, mime)
            externalHandlerLaunch(relay, name, mime)?.let { return activityLaunch(it) }
        }
        return openSelection(entry.uri, mime)
    }

    private fun externalFileLaunch(entry: ResourceEntry, mime: String, component: ComponentName): Bundle {
        val relay = registerDesktopFile(entry, mime)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(relay, mime)
            setComponent(component)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            putExtra(FileSelectionContract.EXTRA_RESULT_NAME, entry.metadata.name)
            putExtra(FileSelectionContract.EXTRA_RESULT_MIME, mime)
            putExtra(FileSelectionContract.EXTRA_RESULT_AUTHORITATIVE_URI, entry.uri.toString())
            putExtra("displayName", entry.metadata.name)
            putExtra("mimeType", mime)
            clipData = ClipData.newRawUri(entry.metadata.name, relay)
        }
        app.grantUriPermission(component.packageName, relay, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return activityLaunch(intent)
    }

    private fun registerDesktopFile(entry: ResourceEntry, mime: String): Uri =
        FileSelectionRelayProvider.register(app, entry.uri, entry.metadata.name, mime, entry.metadata.sizeBytes)

    private fun activityLaunch(intent: Intent): Bundle = Bundle().apply {
        putInt("version", VERSION)
        putParcelable("launch", pendingLaunch(intent))
    }

    private fun installedInfiniPlayComponent(): ComponentName? {
        val component = ComponentName("com.infiniplay", "com.infiniplay.PlayActivity")
        return runCatching {
            val info = if (Build.VERSION.SDK_INT >= 33) app.packageManager.getActivityInfo(
                component, PackageManager.ComponentInfoFlags.of(0L))
            else @Suppress("DEPRECATION") app.packageManager.getActivityInfo(component, 0)
            component.takeIf { info.exported && info.enabled && info.applicationInfo.enabled }
        }.getOrNull()
    }

    private fun isInfiniPlayFile(entry: ResourceEntry): Boolean {
        val extension = ExternalAppDefaults.extensionOf(entry.metadata.name) ?: return false
        if (extension !in INFINIPLAY_EXTENSIONS) return false
        // .md is also a common Markdown book suffix. Only treat it as a Genesis
        // cartridge when its standard Sega header is present at offset 256.
        if (extension == "md") {
            return runCatching {
                app.contentResolver.openInputStream(entry.uri)?.use { input ->
                    var skipped = 0L
                    while (skipped < 256L) {
                        val count = input.skip(256L - skipped)
                        if (count > 0L) skipped += count
                        else {
                            if (input.read() < 0) return@use false
                            skipped++
                        }
                    }
                    val signature = ByteArray(4)
                    var read = 0
                    while (read < signature.size) {
                        val count = input.read(signature, read, signature.size - read)
                        if (count < 0) return@use false
                        read += count
                    }
                    signature.contentEquals(byteArrayOf('S'.code.toByte(), 'E'.code.toByte(),
                        'G'.code.toByte(), 'A'.code.toByte()))
                } ?: false
            }.getOrDefault(false)
        }
        return true
    }

    /** Resolve Android handlers without selecting InfiniPlay's wildcard for unrelated files. */
    private fun externalHandlerLaunch(relay: Uri, name: String, mime: String): Intent? {
        val base = Intent(Intent.ACTION_VIEW).setDataAndType(relay, mime)
        val matches = try {
            @Suppress("DEPRECATION")
            app.packageManager.queryIntentActivities(base, PackageManager.MATCH_DEFAULT_ONLY)
        } catch (_: Exception) { emptyList() }
        val recipients = matches.mapNotNull { resolveInfo ->
            val activity = resolveInfo.activityInfo ?: return@mapNotNull null
            if (!activity.exported || !activity.enabled || !activity.applicationInfo.enabled ||
                activity.packageName == app.packageName || activity.packageName == "com.infiniplay") return@mapNotNull null
            ComponentName(activity.packageName, activity.name)
        }.distinct()
        if (recipients.isEmpty()) return null
        val systemDefault = runCatching {
            @Suppress("DEPRECATION")
            app.packageManager.resolveActivity(base, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.let {
                ComponentName(it.packageName, it.name)
            }
        }.getOrNull()?.takeIf { it in recipients }
        if (systemDefault != null) {
            app.grantUriPermission(systemDefault.packageName, relay, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            return Intent(base).setComponent(systemDefault).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION
            ).apply { clipData = ClipData.newRawUri(name, relay) }
        }
        recipients.forEach { app.grantUriPermission(it.packageName, relay, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        val choices = recipients.map { component -> Intent(base).setComponent(component) }
        val launch = if (choices.size == 1) {
            choices.single().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } else {
            Intent.createChooser(choices.first(), "Open $name").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                putExtra(Intent.EXTRA_INITIAL_INTENTS, choices.drop(1).toTypedArray())
            }
        }
        launch.clipData = ClipData.newRawUri(name, relay)
        return launch
    }

    private fun desktopChild(directory: Path, filename: String): Path {
        require(filename.isNotEmpty() && filename != "." && filename != ".." &&
            '/' !in filename && filename.none { it == 0.toChar() })
        return directory.resolve(filename).also {
            check(isDesktopEntry(it)) { "This desktop item has moved or been removed." }
        }
    }

    private fun removeDesktopEntry(args: Bundle): Bundle {
        val workspace = requireNotNull(args.getString("name"))
        val directory = desktopDirectory(workspace)
        val source = desktopChild(directory, requireNotNull(args.getString("entry")))
        val removedRoot = ensureDirectory(launchRoot().resolve("removed-desktop"))
        val destination = ensureDirectory(removedRoot.resolve(workspace))
        try {
            Files.move(source, destination.resolve(source.fileName))
        } catch (_: FileAlreadyExistsException) {
            val separateDirectory = Files.createTempDirectory(destination, "item-")
            Files.move(source, separateDirectory.resolve(source.fileName))
        }
        return Bundle()
    }

    private fun transferDesktopEntry(args: Bundle): Bundle {
        val directory = desktopDirectory(requireNotNull(args.getString("name")))
        val source = desktopChild(directory, requireNotNull(args.getString("entry")))
        val destination = args.getString("destination")?.let { filename ->
            val folder = desktopChild(directory, filename)
            require(folder != source) { "An item cannot be moved into itself." }
            val origin = local.uriFor(folder.toFile())
            if (Files.isDirectory(folder, NOFOLLOW_LINKS)) origin else resolveOpenTarget(origin)
        }
        val request = DesktopTransferRequests.Request(
            local.uriFor(source.toFile()),
            local.uriFor(directory.toFile()),
            destination,
            args.getBoolean("move"),
            args.getBinder("home-callback"),
        )
        return launchDesktopTransfer(request)
    }

    private fun dragSource(args: Bundle): Uri {
        val token = requireNotNull(args.getString("drag"))
        return requireNotNull(DesktopTransferRequests.takeDrag(token)) { "This desktop drop is no longer available." }
    }

    private fun routeDrop(args: Bundle): Bundle {
        val name = requireNotNull(args.getString("name"))
        val directory = desktopDirectory(name)
        val source = args.getString("entry")?.let { local.uriFor(desktopChild(directory, it).toFile()) }
            ?: dragSource(args)
        val target = LauncherFileDrags.target(
            args.getFloat("screenX"), args.getFloat("screenY"), args.getString("surface"),
            args.getFloat("localX"), args.getFloat("localY"),
        )
        val folder = target?.folder ?: args.getString("destination")?.takeIf { target == null }?.let {
            local.uriFor(desktopChild(directory, it).toFile())
        }
        val destination = folder?.let(::resolveOpenTarget) ?: target?.directory
        if (destination != null) {
            check(source != destination) { "An item cannot be moved into itself." }
            if (local.refForUri(source) != null && local.refForUri(destination) != null) {
                val origin = local.fileFor(source).toPath()
                val targetPath = local.fileFor(destination).toPath()
                check(!targetPath.toRealPath().startsWith(origin.toRealPath())) {
                    "A folder cannot be transferred into itself or its subfolders."
                }
            }
            val destinationTree = local.refForUri(destination)?.let {
                managedTreeFor(local.fileFor(destination).toPath())
            }
            val desktopTree = desktopRoot().toRealPath()
            val moved = moveManagedItem(source, destination) { destinationPath ->
                if (destinationTree == desktopTree &&
                    destinationPath.parent?.toRealPath() == desktopTree
                ) requireDesktopRoom(destinationPath)
            }
            if (moved != null) {
                local.refForUri(source)?.let { clearDesktopPlacement(local.fileFor(source).toPath(), moved) }
                return Bundle().apply { putBoolean("desktopChanged", true) }
            }
            // An outside drop into the desktop tree adds a link. Other Folder
            // browser destinations retain InfiniFolder's normal transfer behavior.
            if (destinationTree == desktopTree) {
                createFileShortcut(source, destination) {
                    val destinationPath = local.fileFor(destination).toPath()
                    if (destinationPath.parent?.toRealPath() == desktopTree) requireDesktopRoom(destinationPath)
                }
                return Bundle().apply { putBoolean("desktopChanged", true) }
            }
            return launchDesktopTransfer(DesktopTransferRequests.Request(
                source, local.uriFor(directory.toFile()), destination, move = true,
                changed = args.getBinder("home-callback"),
            ))
        }
        if (!args.containsKey("column")) {
            if (args.getBoolean("occupied")) error("That desktop slot is occupied.")
            return Bundle().apply { putBoolean("ignored", true) }
        }
        return synchronized(workspaceLock) { dropDesktopEntry(args, source) }
    }

    private fun dropDesktopEntry(args: Bundle, source: Uri = dragSource(args)): Bundle {
        val workspace = requireNotNull(args.getString("name"))
        val directory = desktopDirectory(workspace)
        val destination = local.uriFor(directory.toFile())
        val expected = args.getString("expected")
        val path = directory.resolve(DESKTOP_CONFIG)
        check(readSharedFile(path, MAX_LAYOUT_BYTES, "desktop settings") == expected) {
            "The desktop layout changed. Try the drop again."
        }
        val layout = requireNotNull(args.getString("layout"))
        require(layout.toByteArray(Charsets.UTF_8).size <= MAX_LAYOUT_BYTES)
        val column = args.getInt("column", -1)
        val row = args.getInt("row", -1)
        val desktopEntry = args.getString("entry")
        if (desktopEntry != null) {
            desktopChild(directory, desktopEntry)
            saveDesktopDrop(path, expected, layout, desktopEntry, column, row)
            return Bundle().apply { putBoolean("desktopChanged", true) }
        }
        val moved = moveManagedItem(source, destination) { requireDesktopRoom(directory) }
        val target = if (moved != null) {
            local.refForUri(source)?.let { clearDesktopPlacement(local.fileFor(source).toPath(), moved) }
            moved.toFile()
        } else {
            local.fileFor(createFileShortcut(source, destination) {
                requireDesktopRoom(directory)
            }.uri)
        }
        check(target.parentFile?.toPath()?.toRealPath() == directory)
        desktopChild(directory, target.name)
        saveDesktopDrop(path, expected, layout, target.name, column, row)
        return Bundle().apply { putBoolean("desktopChanged", true) }
    }

    /** Moves only between InfiniLaunch-managed trees; other Folder drops keep Folder's policy. */
    private fun moveManagedItem(
        source: Uri,
        destination: Uri,
        beforeMove: (Path) -> Unit = {},
    ): Path? {
        if (local.refForUri(source) == null || local.refForUri(destination) == null) return null
        val sourcePath = local.fileFor(source).toPath().toAbsolutePath().normalize()
        val requestedDestination = local.fileFor(destination).toPath().toAbsolutePath().normalize()
        val sourceTree = managedTreeFor(sourcePath) ?: return null
        val destinationTree = managedTreeFor(requestedDestination) ?: return null
        check(sourceTree == programsRoot().toRealPath() || sourceTree == desktopRoot().toRealPath())
        check(destinationTree == programsRoot().toRealPath() || destinationTree == desktopRoot().toRealPath())
        val sourceReal = sourcePath.toRealPath()
        val destinationDirectory = requestedDestination.toRealPath()
        require(Files.isDirectory(destinationDirectory, NOFOLLOW_LINKS)) { "The drop destination is not a folder." }
        if (Files.isDirectory(sourcePath, NOFOLLOW_LINKS)) {
            check(!destinationDirectory.startsWith(sourceReal)) {
                "A folder cannot be moved into itself or its subfolders."
            }
        }
        if (sourceReal.parent == destinationDirectory) return sourcePath
        beforeMove(destinationDirectory)
        val target = destinationDirectory.resolve(sourcePath.fileName)
        Files.move(sourcePath, target)
        return target
    }

    private fun managedTreeFor(path: Path): Path? {
        if (!Files.exists(path, NOFOLLOW_LINKS) || Files.isSymbolicLink(path)) return null
        val real = path.toRealPath()
        return listOf(programsRoot().toRealPath(), desktopRoot().toRealPath())
            .firstOrNull { real.startsWith(it) }
    }

    /** Remove a root desktop tile's placement after the file itself leaves that workspace. */
    private fun clearDesktopPlacement(source: Path, movedTo: Path) {
        val sourceWorkspace = source.parent ?: return
        val desktop = desktopRoot().toRealPath()
        if (sourceWorkspace.parent?.toRealPath() != desktop ||
            movedTo.parent?.toRealPath() == sourceWorkspace.toRealPath()
        ) return
        val path = sourceWorkspace.resolve(DESKTOP_CONFIG)
        runCatching {
            val expected = readSharedFile(path, MAX_LAYOUT_BYTES, "desktop settings") ?: return
            val document = JSONObject(expected)
            val current = document.optJSONArray("launchers") ?: return
            val launchers = JSONArray()
            var changed = false
            for (index in 0 until current.length()) {
                val entry = current.getJSONObject(index)
                if (entry.optString("file") == source.fileName.toString()) changed = true
                else launchers.put(entry)
            }
            if (changed) replaceSharedFile(path, expected,
                document.put("launchers", launchers).toString().toByteArray(Charsets.UTF_8),
                MAX_LAYOUT_BYTES, "desktop settings")
        }.onFailure { DiagnosticLog.record("launch.desktop-move-placement", source.toString(), it) }
    }

    /** Publish a durable .iflink in a Folder-owned directory. */
    private fun createFileShortcut(
        source: Uri,
        destination: Uri,
        beforeCreate: () -> Unit = {},
    ): ResourceEntry {
        val provider = StorageRuntime.get(app).provider
        val parent = requireNotNull(provider.refForUri(destination)) {
            "InfiniFolder cannot write a link to this folder."
        }
        val parentEntry = when (val result = provider.stat(parent)) {
            is ProviderResult.Success -> result.value
            is ProviderResult.Failure -> throw IOException(result.message, result.cause)
            is ProviderResult.Unsupported -> error("InfiniFolder cannot inspect the destination folder.")
        }
        require(parentEntry.metadata.isDirectory) { "The drop destination is not a folder." }

        val original = provider.refForUri(source)?.let { ref ->
            when (val result = provider.stat(ref)) {
                is ProviderResult.Success -> result.value
                is ProviderResult.Failure -> throw IOException(result.message, result.cause)
                is ProviderResult.Unsupported -> null
            }
        }
        val resolved = original?.takeIf { LinkResolver.kind(it.metadata) != null }?.let { entry ->
            when (val result = LinkResolver.resolve(provider, entry)) {
                is ProviderResult.Success -> result.value
                is ProviderResult.Failure -> throw IOException(result.message, result.cause)
                is ProviderResult.Unsupported -> error("InfiniFolder cannot resolve this link.")
            }
        }
        val targetUri = resolved?.uri ?: source
        val label = resolved?.name?.takeIf { it.isNotBlank() }
            ?: original?.metadata?.name?.takeIf { it.isNotBlank() }
            ?: source.lastPathSegment?.takeIf { it.isNotBlank() }
            ?: "Item"
        val targetEntry = resolved?.entry ?: original
        val shortcut = FileShortcut(
            targetUri = targetUri.toString(),
            displayName = label,
            mimeType = resolved?.mime ?: targetEntry?.metadata?.mimeType ?: "application/octet-stream",
            targetIsDirectory = targetEntry?.metadata?.isDirectory == true,
        )
        if (targetEntry?.metadata?.isDirectory == true && local.refForUri(targetUri) != null &&
            local.refForUri(destination) != null
        ) {
            val sourceFolder = local.fileFor(targetUri).toPath().toRealPath()
            val destinationFolder = local.fileFor(destination).toPath().toRealPath()
            check(!destinationFolder.startsWith(sourceFolder)) {
                "A folder cannot contain a link to itself or one of its parent folders."
            }
        }

        val existingEntries = when (val result = provider.list(parent)) {
            is ProviderResult.Success -> result.value
            is ProviderResult.Failure -> throw IOException(result.message, result.cause)
            is ProviderResult.Unsupported -> error("InfiniFolder cannot list the destination folder.")
        }
        existingEntries.firstOrNull { entry ->
            entry.metadata.name.endsWith(".iflink", ignoreCase = true) && !entry.metadata.isDirectory &&
                readShortcut(provider, entry)?.targetUri == shortcut.targetUri
        }?.let { return it }

        beforeCreate()
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(shortcut.targetUri.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(java.util.Locale.ROOT, it) }
        val occupiedNames = existingEntries.mapTo(hashSetOf()) { it.metadata.name }
        var filename = "$digest.iflink"
        var suffix = 1
        while (filename in occupiedNames) filename = "$digest-${suffix++}.iflink"
        val created = when (val result = provider.createFile(parent, filename, FileShortcut.MIME)) {
            is ProviderResult.Success -> result.value
            is ProviderResult.Failure -> throw IOException(result.message, result.cause)
            is ProviderResult.Unsupported -> error("InfiniFolder cannot create a link in this folder.")
        }
        try {
            when (val result = provider.openWrite(created.ref)) {
                is ProviderResult.Success -> result.value.use { stream ->
                    stream.write(shortcut.encode().toByteArray(Charsets.UTF_8))
                    stream.flush()
                }
                is ProviderResult.Failure -> throw IOException(result.message, result.cause)
                is ProviderResult.Unsupported -> error("InfiniFolder cannot write a link in this folder.")
            }
        } catch (error: Exception) {
            runCatching { provider.delete(created.ref) }
            throw error
        }
        return created
    }

    private fun readShortcut(provider: com.infinifolder.storage.StorageProvider, entry: ResourceEntry): FileShortcut? = runCatching {
        when (val result = provider.openRead(entry.ref)) {
            is ProviderResult.Success -> result.value.use { stream ->
                val bytes = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    if (bytes.size() + count > FileShortcut.MAX_BYTES) return@use null
                    bytes.write(buffer, 0, count)
                }
                FileShortcut.decode(String(bytes.toByteArray(), Charsets.UTF_8))
            }
            else -> null
        }
    }.getOrNull()

    private fun saveDesktopDrop(path: Path, expected: String?, layout: String, filename: String, column: Int, row: Int) {
        val document = JSONObject(layout)
        val previous = document.getJSONArray("launchers")
        val launchers = JSONArray()
        for (index in 0 until previous.length()) {
            val entry = previous.getJSONObject(index)
            if (entry.getString("file") != filename) launchers.put(entry)
        }
        launchers.put(JSONObject().put("file", filename).put("column", column).put("row", row)
            .put("width", 1).put("height", 1))
        saveWorkspace(expected, document.put("launchers", launchers).toString(), path)
    }

    private fun launchDesktopTransfer(request: DesktopTransferRequests.Request): Bundle {
        val intent = Intent(app, DesktopTransferActivity::class.java)
            .setAction(DesktopTransferRequests.ACTION)
            .putExtra(DesktopTransferRequests.TOKEN, DesktopTransferRequests.register(request))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        return Bundle().apply {
            putParcelable("launch", PendingIntent.getActivity(app, launchRequest.incrementAndGet(), intent,
                PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE))
        }
    }

    private fun saveWorkspace(expected: String?, layout: String, path: Path = workspacePath()): Bundle {
        require(layout.toByteArray(Charsets.UTF_8).size <= MAX_LAYOUT_BYTES) { "Workspace layout is too large" }
        val document = JSONObject(layout)
        require(document.getInt("version") == VERSION) { "Unsupported workspace layout" }
        val grid = document.optJSONObject("grid")
        require(!document.has("grid") || grid != null) { "Invalid workspace grid" }
        val columns = grid?.getInt("columns") ?: 6
        val rows = grid?.getInt("rows") ?: 4
        require(columns in 3..12 && rows in 1..MAX_WORKSPACE_ROWS) { "Unsupported workspace grid size" }
        val occupied = mutableSetOf<Int>()
        val widgets = document.getJSONArray("widgets")
        require(widgets.length() <= 14) { "Too many workspace items" }
        val seen = mutableSetOf<String>()
        val bindings = mutableSetOf<Int>()
        var hostedCount = 0
        fun checkBinding(widget: JSONObject) {
            val binding = widget.getInt("binding")
            require(binding > 0 && bindings.add(binding) && widget.getString("provider").length in 1..256) {
                "Invalid widget binding"
            }
        }
        fun checkPlacement(widget: JSONObject, minimum: Int) {
            val x = widget.getInt("column")
            val y = widget.getInt("row")
            val width = widget.getInt("width")
            val height = widget.getInt("height")
            require(x in 0 until columns && y in 0 until rows && width in minimum..columns &&
                height in minOf(minimum, rows)..rows && x + width <= columns && y + height <= rows
            ) { "Widget is outside the workspace grid" }
            if (grid != null) {
                for (row in y until y + height) {
                    for (column in x until x + width) {
                        require(occupied.add(row * columns + column)) { "Workspace widgets overlap" }
                    }
                }
            }
        }
        for (index in 0 until widgets.length()) {
            val widget = widgets.getJSONObject(index)
            val type = widget.getString("type")
            if (type == "programs" || type == "clock") require(seen.add(type)) { "Duplicate workspace widget type" }
            when (type) {
                "programs", "app-widget" -> {
                    checkPlacement(widget, if (type == "programs") 2 else 1)
                    if (type == "app-widget") {
                        require(++hostedCount <= 12) { "Too many application widgets" }
                        checkBinding(widget)
                    }
                }
                "clock" -> {
                    if (widget.has("binding")) checkBinding(widget)
                    if (grid != null || widget.has("column")) checkPlacement(widget, 1)
                }
                else -> error("Unsupported workspace item type")
            }
        }
        val launchers = document.optJSONArray("launchers")
        require(!document.has("launchers") || launchers != null)
        val filenames = mutableSetOf<String>()
        if (launchers != null) {
            require(grid != null && launchers.length() <= MAX_DESKTOP_ENTRIES)
            for (index in 0 until launchers.length()) {
                val entry = launchers.getJSONObject(index)
                val filename = entry.getString("file")
                require(filename.isNotEmpty() && filename != "." && filename != ".." &&
                    '/' !in filename && filenames.add(filename) &&
                    entry.getInt("width") == 1 && entry.getInt("height") == 1)
                checkPlacement(entry, 1)
            }
        }
        replaceSharedFile(path, expected, layout.toByteArray(Charsets.UTF_8), MAX_LAYOUT_BYTES, "workspace layout")
        return Bundle()
    }

    private fun existingCategory(root: Path, relative: String): Path? {
        if (relative.length > MAX_CATEGORY_LENGTH) return null
        var location = root
        for (part in relative.split('/')) {
            if (part.isEmpty() || part == "." || part == ".." || '\u0000' in part) return null
            location = location.resolve(part)
            if (!Files.isDirectory(location, NOFOLLOW_LINKS)) return null
        }
        return location
    }

    private fun sync(): Bundle {
        val cutoff = System.currentTimeMillis()
        val launch = launchRoot()
        val root = ensureDirectory(launch.resolve("programs"))
        val checkpointFile = ensureDirectory(launch.resolve("state")).resolve("install-sync.json")
        val previousText = readCheckpoint(checkpointFile)
        val previous = previousText?.let(::parseCheckpoint)
        val installed = installedApps()
        val desktop = desktopRoot()
        val first = scan(root, desktop)
        val missing = installed.values.filterNot { it.packageName in first.locations }
        first.checkForChanges()
        val current = if (missing.isEmpty()) first else {
            addLinks(root, missing)
            scan(root, desktop).also { it.checkForChanges() }
        }
        ensureCategoryIcons(root, current.locations.values
            .filter { it.startsWith(root) }
            .map(root::relativize))
        check(installed.keys.all { it in current.locations }) { "Programs changed during sync. Try again." }

        val newPackages = if (previous == null || cutoff < previous.cutoff) emptyList()
            else installed.values.filter { it.installedAt > previous.cutoff && it.installedAt <= cutoff }
                .map { it.packageName }
        val pendingPackages = (previous?.pending?.packages.orEmpty() + newPackages)
            .distinct()
            .filter { it in installed }
        val pending = if (pendingPackages.isEmpty()) null
            else Notice(previous?.pending?.id ?: UUID.randomUUID().toString(), pendingPackages)
        val checkpoint = Checkpoint(maxOf(cutoff, previous?.cutoff ?: cutoff), pending)
        val reply = noticeReply(pending, installed, current.locations, root, desktop)
        writeCheckpoint(checkpointFile, previousText, checkpoint)
        return reply
    }

    private fun acknowledge(id: String): Bundle {
        val path = launchRoot().resolve("state").resolve("install-sync.json")
        val raw = readCheckpoint(path) ?: return Bundle()
        val current = parseCheckpoint(raw)
        if (current.pending?.id == id) writeCheckpoint(path, raw, current.copy(pending = null))
        return Bundle()
    }

    private fun installedApps(): Map<String, InstalledApp> {
        // The regular Folder catalog caches its results. Query the same Android inventory
        // directly here so each pass sees current first-install times and reports read errors.
        val pm = app.packageManager
        val packages = if (Build.VERSION.SDK_INT >= 33) pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0))
            else @Suppress("DEPRECATION") pm.getInstalledPackages(0)
        return packages.associate { pkg ->
            val info = requireNotNull(pkg.applicationInfo) { "Android returned incomplete package information" }
            val category = AppCategories.categorize(
                info.category,
                info.flags and ApplicationInfo.FLAG_IS_GAME != 0,
                info.flags and ApplicationInfo.FLAG_SYSTEM != 0,
            )
            val name = runCatching { info.loadLabel(pm).toString() }.getOrNull()
                ?.takeUnless(String::isBlank) ?: pkg.packageName
            pkg.packageName to InstalledApp(pkg.packageName, name.take(MAX_LABEL_LENGTH), category, pkg.firstInstallTime)
        }.also { check(it.isNotEmpty()) { "Android did not return an installed app inventory" } }
    }

    private fun scan(root: Path, desktop: Path): Snapshot {
        val locations = mutableMapOf<String, Path>()
        val observed = mutableMapOf<Path, BasicFileAttributes>()
        var count = 0
        for (tree in listOf(root, desktop)) {
            Files.walkFileTree(tree, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    check(++count <= MAX_TREE_ENTRIES) { "The Programs and desktop trees are too large to sync." }
                    check(tree.relativize(dir).nameCount <= MAX_TREE_DEPTH) {
                        "The Programs and desktop trees are too deeply nested to sync."
                    }
                    observed[dir] = attrs
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    check(++count <= MAX_TREE_ENTRIES) { "The Programs and desktop trees are too large to sync." }
                    if (!attrs.isRegularFile || !file.fileName.toString().endsWith(".iflink", ignoreCase = true)) {
                        return FileVisitResult.CONTINUE
                    }
                    observed[file] = attrs
                    if (attrs.size() > FileShortcut.MAX_BYTES) return FileVisitResult.CONTINUE
                    val packageName = appLinkPackage(file)
                    if (packageName != null) {
                        val previous = locations[packageName]
                        if (previous == null ||
                            (previous.startsWith(tree) && tree.relativize(file.parent) < tree.relativize(previous))
                        ) {
                            locations[packageName] = file.parent
                        }
                    }
                    return FileVisitResult.CONTINUE
                }
            })
        }
        return Snapshot(locations, observed)
    }

    private fun ensureCategoryIcons(root: Path, populated: Collection<Path>) {
        val direct = Files.newDirectoryStream(root).use { children ->
            children.filter { child ->
                !child.fileName.toString().startsWith('.') && Files.isDirectory(child, NOFOLLOW_LINKS)
            }
        }
        val categories = direct.toSet() + populated.filter { it.toString().isNotEmpty() }.map(root::resolve)
        for (directory in categories) {
            if (!Files.isDirectory(directory, NOFOLLOW_LINKS) || directory.toRealPath() != directory) continue
            if (Files.newDirectoryStream(directory).use { entries ->
                    entries.any { it.fileName.toString().startsWith(".icon.", ignoreCase = true) }
                }) continue
            val icon = directory.resolve(".icon.png")
            val staged = Files.createTempFile(directory, ".category-icon-", ".tmp")
            try {
                Files.write(staged, AppCategories.renderCategoryIconPng(directory.fileName.toString()))
                try {
                    Files.move(staged, icon)
                } catch (_: FileAlreadyExistsException) {
                    // Another writer supplied the icon while it was being rendered.
                }
            } finally {
                Files.deleteIfExists(staged)
            }
        }
    }

    private fun appLinkPackage(file: Path): String? {
        val text = readBounded(file, FileShortcut.MAX_BYTES) ?: return null
        val link = try {
            FileShortcut.decode(text)
        } catch (_: JSONException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        }
        val target = Uri.parse(link.targetUri)
        return if (!link.targetIsDirectory && AppsUri.isAppUri(target)) AppsUri.getPackageName(target)
        else null
    }

    private fun addLinks(root: Path, missing: List<InstalledApp>) {
        for ((category, packages) in missing.groupBy { it.category }) {
            check(category in AppCategories.ALL_CATEGORIES)
            check(root.toRealPath() == root) { "The Programs root has changed" }
            val directory = ensureDirectory(root.resolve(category))
            for (item in packages) {
                check(directory.toRealPath() == directory) { "The Programs category has changed" }
                val link = FileShortcut(
                    targetUri = AppsUri.appUri(item.packageName, category).toString(),
                    displayName = item.label,
                )
                // The full tree has already been checked for this package. Publish
                // only this link instead of rereading every existing category link.
                val key = MessageDigest.getInstance("SHA-256")
                    .digest(link.targetUri.toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(java.util.Locale.ROOT, it) }
                val target = directory.resolve("$key.iflink")
                val staged = Files.createTempFile(directory, ".link-", ".tmp")
                try {
                    Files.write(staged, link.encode().toByteArray(Charsets.UTF_8))
                    try {
                        Files.move(staged, target)
                    } catch (occupied: java.nio.file.FileAlreadyExistsException) {
                        if (!Files.isRegularFile(target, NOFOLLOW_LINKS) ||
                            appLinkPackage(target) != item.packageName
                        ) throw occupied
                    }
                } finally {
                    Files.deleteIfExists(staged)
                }
            }
        }
    }

    private fun noticeReply(
        notice: Notice?,
        installed: Map<String, InstalledApp>,
        locations: Map<String, Path>,
        programs: Path,
        desktop: Path,
    ): Bundle {
        if (notice == null) return Bundle()
        val packageLocations = notice.packages.associateWith { locations.getValue(it) }
        val items = notice.packages.map { packageName ->
            val label = installed.getValue(packageName).label.replace(Regex("[\\r\\n]"), " ")
            val location = packageLocations.getValue(packageName)
            val path = when {
                location.startsWith(programs) -> programs.relativize(location).toString()
                    .let { if (it.isEmpty()) "Programs" else "Programs/$it" }
                location.startsWith(desktop) -> desktop.relativize(location).toString()
                    .let { if (it.isEmpty()) "Desktop" else "Desktop/$it" }
                else -> error("An app link was found outside the Programs and desktop trees.")
            }
            label to path
        }.sortedWith(compareBy({ it.second }, { it.first }))
        check(items.sumOf { it.first.length + it.second.length + 24 } <= MAX_NOTICE_CHARACTERS) {
            "There are too many new apps to report in one Programs sync."
        }
        val category = if (notice.packages.all { packageLocations.getValue(it).startsWith(programs) }) {
            notice.packages.map { programs.relativize(packageLocations.getValue(it)).toString() }
                .distinct().singleOrNull()?.takeIf(String::isNotEmpty)
        } else null
        return Bundle().apply {
            putString("noticeId", notice.id)
            putStringArrayList("labels", ArrayList(items.map { it.first }))
            putStringArrayList("folders", ArrayList(items.map { it.second }))
            category?.let { putString("category", it) }
        }
    }

    private fun readCheckpoint(path: Path): String? =
        readSharedFile(path, MAX_CHECKPOINT_BYTES, "install checkpoint")

    private fun readSharedFile(path: Path, limit: Int, label: String): String? {
        check(Files.isDirectory(path.parent, NOFOLLOW_LINKS) && path.parent.toRealPath() == path.parent) {
            "InfiniLaunch $label directory is unavailable"
        }
        if (Files.notExists(path, NOFOLLOW_LINKS)) return null
        check(Files.isRegularFile(path, NOFOLLOW_LINKS)) { "InfiniLaunch $label is not a regular file" }
        return checkNotNull(readBounded(path, limit)) { "InfiniLaunch $label is too large" }
    }

    private fun parseCheckpoint(raw: String): Checkpoint {
        try {
            val json = JSONObject(raw)
            require(json.getInt("version") == VERSION)
            val cutoff = json.getLong("cutoff")
            require(cutoff >= 0)
            val pending = json.optJSONObject("pending")?.let { record ->
                val id = record.getString("id")
                require(UUID.fromString(id).toString() == id)
                val packages = record.getJSONArray("packages")
                Notice(id, List(packages.length()) { packages.getString(it) })
            }
            require(json.isNull("pending") || pending != null)
            return Checkpoint(cutoff, pending)
        } catch (error: Exception) {
            throw IllegalStateException("InfiniLaunch install checkpoint is invalid. Repair it in InfiniFolder.", error)
        }
    }

    private fun writeCheckpoint(path: Path, expected: String?, checkpoint: Checkpoint) {
        val content = JSONObject().apply {
            put("version", VERSION)
            put("cutoff", checkpoint.cutoff)
            checkpoint.pending?.let { pending ->
                put("pending", JSONObject().put("id", pending.id).put("packages", JSONArray(pending.packages)))
            }
        }.toString().toByteArray(Charsets.UTF_8)
        replaceSharedFile(path, expected, content, MAX_CHECKPOINT_BYTES, "install checkpoint")
    }

    private fun replaceSharedFile(path: Path, expected: String?, content: ByteArray, limit: Int, label: String) {
        check(content.size <= limit) { "InfiniLaunch $label is too large" }
        check(readSharedFile(path, limit, label) == expected) { "InfiniLaunch $label has changed. Try again." }
        val temporary = Files.createTempFile(path.parent, ".infinilaunch-", ".tmp")
        try {
            FileOutputStream(temporary.toFile()).use { output ->
                output.write(content)
                output.fd.sync()
            }
            check(readSharedFile(path, limit, label) == expected) { "InfiniLaunch $label has changed. Try again." }
            Files.move(temporary, path, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    companion object {
        const val CALLER = "com.infinilaunch"
        const val METHOD = "com.infinifolder.launch.PROGRAMS"
        const val EDIT_DIRECTORY = "application/vnd.infinilaunch.edit-directory"
        private val INFINIPLAY_EXTENSIONS = setOf(
            "gba", "agb", "ngp", "ngc", "ngpc", "ws", "wsc", "cso", "nds", "3ds", "cci", "cxi", "3dsx",
            "z64", "n64", "v64", "fds", "nes", "gb", "gbc", "sg", "sms", "gg", "md", "gen", "smd",
            "32x", "pce", "lnx", "lyx", "a26", "a52", "car", "a78", "vb", "vboy", "neo", "sfc", "smc",
            "rom", "bin", "iso", "cue", "chd", "m3u",
        )
        private const val DEFAULT_DOCK_LAYOUT =
            """<folder version="1" layout="horizontal" visibleIcons="5" backgroundAlpha="0.20"/>"""
        private const val LEGACY_DOCK_LAYOUT =
            """<folder version="1" layout="horizontal" visibleIcons="5" backgroundAlpha="0.70"/>"""
        private const val PIN_SCHEME = "infinilaunch-shortcut"
        private val launchRequest = AtomicInteger()
        private const val VERSION = 1
        private const val MAX_TREE_ENTRIES = 100_000
        private const val MAX_TREE_DEPTH = 128
        private const val MAX_LABEL_LENGTH = 200
        private const val MAX_CATEGORY_LENGTH = 4096
        private const val MAX_NOTICE_CHARACTERS = 160_000
        private const val MAX_WORKSPACE_ROWS = 128
        private const val DEFAULT_DESKTOP = "Home"
        private const val DESKTOP_CONFIG = ".desktop.json"
        private const val MAX_DESKTOP_ENTRIES = 256
        private const val MAX_DESKTOP_ICON_PX = 192
        private const val MAX_LAYOUT_BYTES = 128 * 1024
        private const val MAX_CHECKPOINT_BYTES = 256 * 1024

        private fun attributes(path: Path) = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)

        private fun ensureDirectory(path: Path): Path {
            // Parents are checked one segment at a time. A symlink is never a valid directory here.
            if (Files.notExists(path, NOFOLLOW_LINKS)) {
                try {
                    Files.createDirectory(path)
                } catch (_: FileAlreadyExistsException) {
                    // Another process may have just made the directory.
                }
            }
            check(Files.isDirectory(path, NOFOLLOW_LINKS) && path.toRealPath() == path) {
                "InfiniLaunch requires real directories under shared internal storage."
            }
            return path
        }

        private fun readBounded(path: Path, limit: Int): String? {
            val buffer = ByteArray(4096)
            val output = ByteArrayOutputStream()
            Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
                while (true) {
                    val chunk = input.read(buffer, 0, minOf(buffer.size, limit + 1 - output.size()))
                    if (chunk == -1) break
                    if (output.size() + chunk > limit) return null
                    output.write(buffer, 0, chunk)
                }
            }
            return output.toString(Charsets.UTF_8.name())
        }
    }
}
