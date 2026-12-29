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
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.util.Xml
import com.infinifolder.apps.AppCategories
import com.infinifolder.apps.AppsUri
import com.infinifolder.mime.MimeRegistry
import com.infinifolder.model.ProviderResult
import com.infinifolder.model.ResourceEntry
import com.infinifolder.overlay.LauncherFileDrags
import com.infinifolder.shortcut.ShortcutInfo
import com.infinifolder.storage.ContainerLinksProvider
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
import java.io.StringReader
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
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt
import org.xmlpull.v1.XmlPullParser

/** Owns the shared Programs tree and install checkpoint for the verified InfiniLaunch caller. */
internal class LaunchProgramsBroker(private val app: Context) {
    private val local by lazy { LocalStorageProvider(app) }
    private val iconResolver by lazy { ResourceIconResolver(app) }
    private val checkpointLock = Any()
    private val workspaceLock = Any()
    private val desktopMigrationLock = Any()
    private val dockLock = Any()
    private val desktopObserverHandler = Handler(Looper.getMainLooper())
    private var desktopObserver: FileObserver? = null
    private var observedDesktopDirectory: Path? = null
    private val refreshObservedDesktop = Runnable {
        com.infinifolder.overlay.LauncherFileDrags.notifyHomeChanged()
    }

    private data class InstalledApp(
        val packageName: String,
        val label: String,
        val category: String,
        val installedAt: Long,
        val isSystemPackage: Boolean,
    )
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
        require(args.getInt("version") == PROTOCOL_VERSION) { "Unsupported Programs protocol" }
        return try {
            val result = when (args.getString("operation")) {
                "notification-badges" -> {
                    if (args.containsKey("enabled")) {
                        val enabled = args.getBoolean("enabled")
                        // InfiniLaunch opting in also enables the ordinary Folder
                        // browser, so the same app links show counts in both places.
                        AppNotificationBadges.setEnabled(app, false, enabled)
                        AppNotificationBadges.setEnabled(app, true, enabled)
                    }
                    Bundle().apply {
                        putBoolean("enabled", AppNotificationBadges.enabled(app, true))
                        putBoolean("permissionGranted", AppNotificationBadges.hasAccess(app))
                    }
                }
                "directory" -> directory(args.getString("category"))
                "dock" -> synchronized(dockLock) { dock() }
                "save-dock-settings" -> synchronized(dockLock) { saveDockSettings(args) }
                "remove-dock-entry" -> synchronized(dockLock) { removeDockEntry(args) }
                "move-dock-entry" -> synchronized(dockLock) { moveDockEntry(args) }
                "workspace" -> synchronized(workspaceLock) { workspace() }
                "desktop" -> synchronized(workspaceLock) { desktop(create = null, select = null) }
                "desktop-entry-appearance" -> synchronized(workspaceLock) { desktopEntryAppearance(args) }
                "desktop-notification-counts" -> desktopNotificationCounts(args)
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
                "change-icon" -> changeIcon(args)
                "register-drag-host" -> {
                    val lifetime = requireNotNull(args.getBinder("lifetime"))
                    val callback = args.getBinder("callback")
                    if (callback != null) LauncherFileDrags.attach(lifetime, callback)
                    else {
                        LauncherFileDrags.detach(lifetime)
                        if (!LauncherFileDrags.attached) stopObservingDesktop()
                    }
                    if (callback != null) {
                        runCatching { watchDesktopDirectory(activeDesktop(desktopRoot())) }
                    }
                    Bundle()
                }
                "route-drop" -> synchronized(dockLock) { routeDrop(args) }
                "dock-drop-preview" -> {
                    LauncherFileDrags.previewDockDrop(args.getBoolean("active"),
                        args.getFloat("localX"), args.getFloat("localY"),
                        args.getFloat("screenX"), args.getFloat("screenY"))
                    Bundle()
                }
                "transfer-desktop-entry" -> transferDesktopEntry(args)
                "drop-desktop-entry" -> synchronized(dockLock) {
                    synchronized(workspaceLock) { dropDesktopEntry(args) }
                }
                "remove-desktop-entry" -> synchronized(workspaceLock) { removeDesktopEntry(args) }
                "create-desktop-link" -> synchronized(workspaceLock) { createDesktopLink(args) }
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
                "pin-folder-shortcut" -> synchronized(workspaceLock) { pinFolderShortcut(args) }
                "remove-desktop-pin" -> synchronized(workspaceLock) {
                    removePin(requireNotNull(args.getString("entry")), requireNotNull(args.getString("targetUri")),
                        desktopDirectory(requireNotNull(args.getString("name"))))
                }
                "pin-shortcut" -> synchronized(dockLock) { pinShortcut(args) }
                "remove-pin" -> synchronized(dockLock) {
                    removePin(requireNotNull(args.getString("entry")), requireNotNull(args.getString("targetUri")))
                }
                "save-workspace" -> synchronized(workspaceLock) {
                    saveWorkspace(args.getString("expected"), requireNotNull(args.getString("layout")))
                }
                "sync" -> synchronized(checkpointLock) { sync() }
                "acknowledge" -> synchronized(checkpointLock) { acknowledge(requireNotNull(args.getString("noticeId"))) }
                else -> throw IllegalArgumentException("Unknown Programs operation")
            }
            result.apply { putInt("version", PROTOCOL_VERSION) }
        } catch (error: Exception) {
            DiagnosticLog.record("launch.programs.failed", args.getString("operation").orEmpty(), error)
            Bundle().apply {
                putInt("version", PROTOCOL_VERSION)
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
        ensureProgramsSort(root)
        ensureCategoryIcons(root, emptyList())
        val focus = category?.takeIf(String::isNotEmpty)?.let { existingCategory(root, it) }
        return Bundle().apply {
            putString("uri", local.uriFor((focus ?: root).toFile()).toString())
            if (focus != null) putString("category", root.relativize(focus).toString())
        }
    }

    private fun ensureProgramsSort(directory: Path) {
        val config = directory.resolve(".folder.xml")
        if (Files.notExists(config, NOFOLLOW_LINKS)) {
            val default = """<folder version="1" sortBy="name" sortDescending="false" directoryIcons="category"/>"""
            try {
                Files.write(config, default.toByteArray(Charsets.UTF_8), CREATE_NEW, WRITE)
            } catch (_: java.nio.file.FileAlreadyExistsException) {
                // Keep a concurrently created file.
            }
        } else if (Files.isRegularFile(config, NOFOLLOW_LINKS)) {
            val existing = readBounded(config, MAX_DOCK_LAYOUT_BYTES) ?: return
            val attributes = runCatching { parseDockAttributes(existing) }.getOrNull() ?: return
            if (!attributes.containsKey("directoryIcons")) {
                attributes["directoryIcons"] = "category"
                replaceSharedFile(config, existing, serializeDockAttributes(attributes).toByteArray(Charsets.UTF_8),
                    MAX_DOCK_LAYOUT_BYTES, "Programs directory presentation")
            }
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
            // Update only exact stock templates emitted by earlier versions.
            runCatching {
                val existing = readBounded(config, 4096)
                val legacy = LEGACY_DOCK_LAYOUTS.firstOrNull { it == existing }
                if (legacy != null) {
                    replaceSharedFile(
                        config, legacy, DEFAULT_DOCK_LAYOUT.toByteArray(Charsets.UTF_8),
                        MAX_DOCK_LAYOUT_BYTES, "dock presentation",
                    )
                }
            }.onFailure { DiagnosticLog.record("launch.dock.presentation", "", it) }
        }
        if (created) seedDock(directory)
        normalizeDockEntries(directory)
        normalizeDockSlotWidth(config)
        val raw = readSharedFile(config, MAX_DOCK_LAYOUT_BYTES, "dock presentation")
            ?: DEFAULT_DOCK_LAYOUT
        return dockBundle(directory, raw)
    }

    private fun normalizeDockSlotWidth(config: Path) {
        if (!Files.isRegularFile(config, NOFOLLOW_LINKS)) return
        runCatching {
            val current = readBounded(config, MAX_DOCK_LAYOUT_BYTES) ?: return@runCatching
            val attributes = parseDockAttributes(current)
            var changed = false
            if (attributes.remove("visibleIcons") != null) changed = true
            if (attributes.putIfAbsent("slotWidthDp", DEFAULT_DOCK_SLOT_WIDTH_DP.toString()) == null) changed = true
            if (attributes.putIfAbsent("borderColor", "#FFBAD8E4") == null) changed = true
            if (attributes.putIfAbsent("borderAlpha", "0.50") == null) changed = true
            if (attributes.putIfAbsent("borderWidthDp", "1") == null) changed = true
            if (changed) {
                val updated = serializeDockAttributes(attributes)
                replaceSharedFile(config, current, updated.toByteArray(Charsets.UTF_8),
                    MAX_DOCK_LAYOUT_BYTES, "dock presentation")
            }
        }.onFailure { DiagnosticLog.record("launch.dock.presentation", "", it) }
    }

    private fun dockBundle(directory: Path, raw: String): Bundle {
        val attributes = runCatching { parseDockAttributes(raw) }.getOrDefault(linkedMapOf())
        val height = attributes["dockHeightDp"]?.toIntOrNull()?.takeIf { it in 56..200 } ?: 100
        val slotWidthDp = attributes["slotWidthDp"]?.toIntOrNull()?.takeIf { it in MIN_DOCK_SLOT_DP..MAX_DOCK_SLOT_DP }
            ?: DEFAULT_DOCK_SLOT_WIDTH_DP
        val visibleIcons = calculateDockIconCount(slotWidthDp)
        val alpha = attributes["backgroundAlpha"]?.toDoubleOrNull()?.takeIf { it in 0.0..1.0 }
            ?.let { (it * 100.0).roundToInt() } ?: 30
        val color = attributes["backgroundColor"]?.takeIf(::isSupportedDockColor)
        val borderColor = attributes["borderColor"]?.takeIf(::isSupportedDockColor) ?: "#FFBAD8E4"
        val borderAlpha = attributes["borderAlpha"]?.toDoubleOrNull()?.takeIf { it in 0.0..1.0 }
            ?.let { (it * 100.0).roundToInt() } ?: 50
        val borderWidth = attributes["borderWidthDp"]?.toFloatOrNull()?.takeIf { it in 0f..8f }
            ?.roundToInt() ?: 1
        return Bundle().apply {
            putString("uri", local.uriFor(directory.toFile()).toString())
            putString("configXml", raw)
            putInt("heightDp", height)
            putInt("slotWidthDp", slotWidthDp)
            putInt("visibleIcons", visibleIcons)
            putInt("backgroundAlpha", alpha)
            putString("backgroundColor", color)
            putInt("borderAlpha", borderAlpha)
            putInt("borderWidthDp", borderWidth)
            putString("borderColor", borderColor)
        }
    }

    private fun saveDockSettings(args: Bundle): Bundle {
        val directory = dockRoot()
        val config = directory.resolve(".folder.xml")
        val expected = requireNotNull(args.getString("expected")) {
            "Dock settings are unavailable. Reopen the dock and try again."
        }
        val current = readSharedFile(config, MAX_DOCK_LAYOUT_BYTES, "dock presentation")
        check(current == expected) { "Dock settings have changed. Reopen the dock settings and try again." }
        val attributes = parseDockAttributes(expected)
        val height = args.getInt("heightDp")
        val slotWidthDp = args.getInt("slotWidthDp", attributes["slotWidthDp"]?.toIntOrNull() ?: DEFAULT_DOCK_SLOT_WIDTH_DP)
        val alpha = args.getInt("backgroundAlpha")
        require(height in 56..200) { "Dock height must be between 56 and 200 dp." }
        require(slotWidthDp in MIN_DOCK_SLOT_DP..MAX_DOCK_SLOT_DP) { "Dock slot width must be between 32 and 192 dp." }
        require(alpha in 0..100) { "Dock background opacity must be between 0 and 100%." }
        val color = args.getString("backgroundColor")
        require(color == null || isSupportedDockColor(color)) { "Choose a supported dock background color." }
        val borderAlpha = args.getInt("borderAlpha", attributes["borderAlpha"]?.toDoubleOrNull()
            ?.takeIf { it in 0.0..1.0 }?.let { (it * 100).roundToInt() } ?: 50)
        val borderWidth = args.getInt("borderWidthDp", attributes["borderWidthDp"]?.toFloatOrNull()
            ?.takeIf { it in 0f..8f }?.roundToInt() ?: 1)
        val borderColor = args.getString("borderColor") ?: attributes["borderColor"] ?: "#FFBAD8E4"
        require(borderAlpha in 0..100) { "Dock border opacity must be between 0 and 100%." }
        require(borderWidth in 0..8) { "Dock border width must be between 0 and 8 dp." }
        require(isSupportedDockColor(borderColor)) { "Choose a supported dock border color." }
        attributes["version"] = "1"
        attributes["layout"] = "horizontal"
        attributes["dockHeightDp"] = height.toString()
        attributes["slotWidthDp"] = slotWidthDp.toString()
        attributes.remove("visibleIcons")
        attributes["backgroundAlpha"] = "%.2f".format(java.util.Locale.ROOT, alpha / 100.0)
        if (color == null) attributes.remove("backgroundColor") else attributes["backgroundColor"] = color
        attributes["borderAlpha"] = "%.2f".format(java.util.Locale.ROOT, borderAlpha / 100.0)
        attributes["borderWidthDp"] = borderWidth.toString()
        attributes["borderColor"] = borderColor
        val updated = serializeDockAttributes(attributes)
        replaceSharedFile(config, expected, updated.toByteArray(Charsets.UTF_8), MAX_DOCK_LAYOUT_BYTES, "dock presentation")
        return dockBundle(directory, updated)
    }

    private fun parseDockAttributes(raw: String): LinkedHashMap<String, String> {
        require(raw.toByteArray(Charsets.UTF_8).size <= MAX_DOCK_LAYOUT_BYTES) { "Dock settings are too large." }
        val parser = Xml.newPullParser().apply {
            setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
            setInput(StringReader(raw))
        }
        require(parser.nextTag() == XmlPullParser.START_TAG && parser.name == "folder") {
            "Dock settings must have a folder root."
        }
        require(parser.getAttributeValue(null, "version") == "1") { "Unsupported dock settings version." }
        val attributes = LinkedHashMap<String, String>()
        for (index in 0 until parser.attributeCount) {
            require(parser.getAttributeNamespace(index).isNullOrEmpty()) {
                "Dock settings cannot use namespaced attributes."
            }
            attributes[parser.getAttributeName(index)] = parser.getAttributeValue(index)
        }
        require(parser.nextTag() == XmlPullParser.END_TAG && parser.name == "folder") {
            "Dock settings cannot contain nested elements."
        }
        var event = parser.next()
        while (event == XmlPullParser.TEXT && parser.isWhitespace) event = parser.next()
        require(event == XmlPullParser.END_DOCUMENT) { "Dock settings contain extra content." }
        val layout = attributes["layout"]
        require(layout == null || layout == "horizontal" || layout == "vertical") { "Dock layout is invalid." }
        attributes["dockHeightDp"]?.toIntOrNull()?.let {
            require(it in 56..200) { "Dock height must be between 56 and 200 dp." }
        }
        attributes["slotWidthDp"]?.let { value ->
            val width = requireNotNull(value.toIntOrNull()) { "Dock slot width must be numeric." }
            require(width in MIN_DOCK_SLOT_DP..MAX_DOCK_SLOT_DP) { "Dock slot width must be between 32 and 192 dp." }
        }
        attributes["visibleIcons"]?.let { value ->
            if (value != "auto") {
                val count = requireNotNull(value.toIntOrNull()) { "Dock icon count must be numeric or auto." }
                require(count in 1..64) { "Choose between 1 and 64 visible dock icons, or use auto." }
            }
        }
        attributes["backgroundAlpha"]?.let { value ->
            val alpha = requireNotNull(value.toDoubleOrNull()) { "Folder background opacity is invalid." }
            require(alpha in 0.0..1.0) { "Folder background opacity is invalid." }
        }
        attributes["backgroundColor"]?.let {
            require(runCatching { android.graphics.Color.parseColor(it) }.isSuccess) { "Folder background color is invalid." }
        }
        attributes["borderAlpha"]?.let { value ->
            val alpha = requireNotNull(value.toDoubleOrNull()) { "Folder border opacity is invalid." }
            require(alpha in 0.0..1.0) { "Folder border opacity is invalid." }
        }
        attributes["borderColor"]?.let {
            require(runCatching { android.graphics.Color.parseColor(it) }.isSuccess) { "Folder border color is invalid." }
        }
        attributes["borderWidthDp"]?.let { value ->
            val width = requireNotNull(value.toFloatOrNull()) { "Folder border width is invalid." }
            require(width in 0f..8f) { "Folder border width must be between 0 and 8 dp." }
        }
        attributes["sortBy"]?.let {
            require(it in setOf("name", "size", "last_used", "type", "modified")) { "Folder sort order is invalid." }
        }
        attributes["sortDescending"]?.let {
            require(it == "true" || it == "false") { "Folder sort direction is invalid." }
        }
        return attributes
    }

    private fun serializeDockAttributes(attributes: Map<String, String>): String =
        attributes.entries.joinToString(prefix = "<folder ", postfix = "/>" , separator = " ") { (name, value) ->
            "$name=\"${value.xmlAttributeEscape()}\""
        }

    private fun String.xmlAttributeEscape(): String = replace("&", "&amp;").replace("\"", "&quot;")
        .replace("<", "&lt;").replace("\n", "&#10;").replace("\r", "&#13;").replace("\t", "&#9;")

    private fun calculateDockIconCount(slotWidthDp: Int): Int {
        val density = app.resources.displayMetrics.density.coerceAtLeast(1f)
        val widthDp = (app.resources.displayMetrics.widthPixels / density).toInt().coerceAtLeast(1)
        return (widthDp / slotWidthDp).coerceIn(1, 64)
    }

    private fun isSupportedDockColor(value: String): Boolean = runCatching {
        require(value.length <= 32)
        android.graphics.Color.parseColor(value)
    }.isSuccess

    private fun dockRoot(): Path = ensureDirectory(launchRoot().resolve("dock"))

    private fun visibleDockEntries(directory: Path): List<Path> =
        Files.newDirectoryStream(directory).use { entries ->
            entries.filter { !it.fileName.toString().startsWith(".") }
                .sortedWith(compareBy<Path> { it.fileName.toString().lowercase(java.util.Locale.ROOT) }
                    .thenBy { it.fileName.toString() })
        }

    private fun dockChild(args: Bundle): Path {
        val uri = Uri.parse(requireNotNull(args.getString("uri")))
        requireNotNull(local.refForUri(uri)) { "This dock item is no longer available." }
        val path = local.fileFor(uri).toPath().toAbsolutePath().normalize()
        val root = dockRoot().toRealPath()
        check(!Files.isSymbolicLink(path) && Files.exists(path, NOFOLLOW_LINKS) &&
            path.toRealPath().parent == root
        ) { "Choose an item directly inside the dock." }
        return path
    }

    private fun removeDockEntry(args: Bundle): Bundle {
        val directory = dockRoot()
        val source = dockChild(args)
        check(source.parent == directory) { "Choose an item directly inside the dock." }
        val removed = ensureDirectory(launchRoot().resolve("removed-dock"))
        val target = removed.resolve(UUID.randomUUID().toString() + "-" + source.fileName)
        Files.move(source, target)
        normalizeDockEntries(directory)
        return Bundle()
    }

    private fun moveDockEntry(args: Bundle): Bundle {
        val directory = dockRoot()
        val source = dockChild(args)
        check(source.parent == directory) { "Choose an item directly inside the dock." }
        val direction = args.getInt("direction")
        require(direction == -1 || direction == 1) { "Invalid dock direction." }
        val entries = visibleDockEntries(directory).toMutableList()
        val index = entries.indexOfFirst { it.toRealPath() == source.toRealPath() }
        check(index >= 0) { "This dock item has moved or been removed." }
        val next = index + direction
        if (next !in entries.indices) return Bundle().apply { putBoolean("changed", false) }
        val selected = entries.removeAt(index)
        entries.add(next, selected)
        normalizeDockEntries(directory, entries)
        return Bundle().apply { putBoolean("changed", true) }
    }

    /** Numbered link names are the persistent dock order; labels remain in link metadata. */
    private fun normalizeDockEntries(directory: Path, entries: List<Path> = visibleDockEntries(directory)) {
        if (entries.isEmpty()) return
        data class Staged(val original: Path, val temporary: Path, val finalName: String)
        val staged = mutableListOf<Staged>()
        try {
            entries.forEachIndexed { index, source ->
                val temporary = directory.resolve(".dock-order-${UUID.randomUUID()}.tmp")
                Files.move(source, temporary)
                staged += Staged(source, temporary, orderedDockName(index + 1, source.fileName.toString()))
            }
            staged.forEach { item ->
                Files.move(item.temporary, directory.resolve(item.finalName))
            }
        } catch (failure: Exception) {
            // Put every item back under its original name if any final rename fails.
            staged.forEach { item ->
                val final = directory.resolve(item.finalName)
                if (!Files.exists(item.temporary, NOFOLLOW_LINKS) && Files.exists(final, NOFOLLOW_LINKS)) {
                    runCatching { Files.move(final, item.temporary) }
                }
            }
            staged.asReversed().forEach { item ->
                if (Files.exists(item.temporary, NOFOLLOW_LINKS) &&
                    !Files.exists(item.original, NOFOLLOW_LINKS)
                ) runCatching { Files.move(item.temporary, item.original) }
            }
            throw failure
        }
    }

    private fun orderedDockName(number: Int, originalName: String): String {
        val ordinal = "%02d".format(java.util.Locale.ROOT, number)
        val base = originalName.replace(Regex("^\\d{2,}(?:\\s+|(?=\\.))"), "")
            .ifBlank { originalName }
        return "$ordinal $base"
    }

    private fun dockAppendName(directory: Path, originalName: String): String {
        normalizeDockEntries(directory)
        return orderedDockName(visibleDockEntries(directory).size + 1, originalName)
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
            val file = directory.resolve("%02d.iflink".format(java.util.Locale.ROOT, used.size))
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

    private fun changeIcon(args: Bundle): Bundle {
        val source = if (args.containsKey("name") || args.containsKey("entry")) {
            val workspace = requireNotNull(args.getString("name"))
            val filename = requireNotNull(args.getString("entry"))
            local.uriFor(desktopChild(desktopDirectory(workspace), filename).toFile())
        } else {
            val uri = Uri.parse(requireNotNull(args.getString("uri")))
            val path = local.fileFor(uri).toPath().normalize()
            val parent = path.parent?.toRealPath()
            val dock = dockRoot().toRealPath()
            val desktop = desktopRoot().toRealPath()
            require(parent == dock || parent?.parent == desktop) {
                "Choose an item directly from the InfiniLaunch dock or desktop."
            }
            uri
        }
        val provider = StorageRuntime.get(app).provider
        val ref = provider.refForUri(source) ?: error("InfiniFolder cannot resolve this item")
        val entry = when (val result = provider.stat(ref)) {
            is ProviderResult.Success -> result.value
            is ProviderResult.Failure -> throw IOException(result.message, result.cause)
            is ProviderResult.Unsupported -> error("InfiniFolder cannot read this item")
        }
        val intent = Intent(app, EmbeddedActionActivity::class.java)
            .setAction(MainActivity.ACTION_OVERLAY_CHANGE_ICON)
            .setData(entry.uri)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return Bundle().apply { putParcelable("launch", pendingLaunch(intent)) }
    }

    fun openSelection(source: Uri, mime: String): Bundle {
        val edit = mime == EDIT_DIRECTORY
        if (edit) return activityLaunch(MainActivity.directoryIntent(app, source))
        val target = resolveOpenTarget(source)
        val packageName = if (AppsUri.isAppUri(target)) requireNotNull(AppsUri.getPackageName(target)) else null
        if (packageName != null && packageName != app.packageName) {
            return Bundle().apply {
                putInt("version", PROTOCOL_VERSION)
                putString("package", packageName)
            }
        }
        val location = if (packageName == app.packageName) ContainerLinksProvider.ROOT else source
        return activityLaunch(HomeItemActivity.launcherIntent(app, location).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun pendingLaunch(intent: Intent): PendingIntent = PendingIntent.getActivity(
        app,
        launchRequest.incrementAndGet(),
        intent,
        PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun resolveOpenTarget(reference: Uri): Uri {
        val source = StorageDocumentsProvider.resolveReference(app, reference)
            ?: error("This shortcut's storage reference is unavailable")
        if (AppsUri.isAppUri(source)) return source
        val provider = StorageRuntime.get(app).provider
        val ref = provider.refForUri(source) ?: return source
        val entry = (provider.stat(ref) as? ProviderResult.Success)?.value ?: return source
        if (LinkResolver.kind(entry.metadata) == null) return source
        return when (val result = LinkResolver.resolve(provider, entry)) {
            is ProviderResult.Success -> StorageDocumentsProvider.resolveReference(app, result.value.uri)
                ?: error("This shortcut's storage reference is unavailable")
            is ProviderResult.Failure -> throw IllegalArgumentException(result.message, result.cause)
            is ProviderResult.Unsupported -> error("This link cannot be opened")
        }
    }

    private fun pinShortcut(args: Bundle, desktop: Path? = null): Bundle {
        val packageName = requireNotNull(args.getString("package"))
        val label = requireNotNull(args.getString("label"))
        val icon = args.getString("icon")
        require(packageName.matches(Regex("[A-Za-z0-9_.]{1,255}")) &&
            label.length in 1..200 && (icon?.length ?: 0) <= 48 * 1024
        ) { "Invalid app shortcut" }
        val path = desktop ?: run {
            dock()
            ensureDirectory(launchRoot().resolve("dock"))
        }
        val targetUri = AppsUri.appUri(packageName, "").toString()
        val shortcut = ShortcutInfo(targetUri, displayNameOverride = label, iconBase64 = icon)
        val safeLabel = label.filter { it.isLetterOrDigit() || it == ' ' || it == '-' }.trim().take(38).ifBlank { "App" }
        val safePackage = packageName.filter { it.isLetterOrDigit() || it == '.' || it == '_' || it == '-' }
            .take(72).ifBlank { "app" }
        val baseName = "$safeLabel ($safePackage).iflink"
        val name = if (desktop == null) dockAppendName(path, baseName) else uniqueLinkName(path, baseName)
        Files.write(path.resolve(name), shortcut.toJson().toByteArray(Charsets.UTF_8), CREATE_NEW, WRITE)
        if (desktop == null) normalizeDockEntries(path)
        return Bundle().apply {
            putString("entry", name)
            putString("targetUri", targetUri)
        }
    }

    private fun pinFolderShortcut(args: Bundle): Bundle {
        val source = Uri.parse(requireNotNull(args.getString("source")))
        val label = requireNotNull(args.getString("label"))
        val icon = args.getString("icon")
        require(args.getString("package") == app.packageName &&
            source.scheme == "content" && source.authority == StorageDocumentsProvider.AUTHORITY &&
            label.length in 1..200 && (icon?.length ?: 0) <= 48 * 1024
        ) { "Invalid InfiniFolder shortcut" }

        val directory = desktopDirectory(activeDesktop(desktopRoot()))
        val created = createFileShortcut(
            source, local.uriFor(directory.toFile()), allowAncestor = true, pinnedLabel = label, pinnedIcon = icon,
        ) { requireDesktopRoom(directory) }
        return Bundle().apply {
            putString("workspace", directory.fileName.toString())
            putString("entry", created.metadata.name)
            putString("targetUri", readShortcut(StorageRuntime.get(app).provider, created)?.targetUri
                ?: error("The new shortcut could not be read"))
        }
    }

    private fun uniqueLinkName(directory: Path, requestedName: String): String {
        fun occupied(candidate: String): Boolean =
            Files.exists(directory.resolve(candidate), NOFOLLOW_LINKS) ||
                Files.newDirectoryStream(directory).use { entries ->
                    entries.any { it.fileName.toString().equals(candidate, ignoreCase = true) }
                }
        if (!occupied(requestedName)) return requestedName
        val stem = requestedName.removeSuffix(".iflink")
        var suffix = 2
        while (true) {
            val candidate = "$stem ($suffix).iflink"
            if (!occupied(candidate)) return candidate
            suffix++
        }
    }

    private fun safeLinkFileName(label: String): String {
        val safeStem = label
            .replace(Regex("[\\u0000-\\u001F\\u007F/\\\\:*?\"<>|]"), "_")
            .trim()
            .trim('.')
            .take(48)
            .ifBlank { "Item" }
        return "$safeStem.iflink"
    }

    private fun removePin(entryName: String, targetUri: String, desktop: Path? = null): Bundle {
        require(entryName == Path.of(entryName).fileName.toString() &&
            entryName.endsWith(".iflink", ignoreCase = true)) { "Invalid pinned link entry" }
        val expectedTarget = Uri.parse(targetUri)
        require(!expectedTarget.scheme.isNullOrBlank() && (desktop != null || AppsUri.isAppUri(expectedTarget))) {
            "Invalid pinned link target"
        }
        val root = desktop ?: dockRoot()
        val path = root.resolve(entryName).normalize()
        check(path.parent == root) { "Pinned link entry must be inside its managed directory" }
        if (Files.isRegularFile(path, NOFOLLOW_LINKS)) {
            val shortcut = runCatching {
                readBounded(path, FileShortcut.MAX_BYTES)?.let(ShortcutInfo::fromJson)
            }.getOrNull()
            if (shortcut?.targetUri == expectedTarget.toString()) Files.deleteIfExists(path)
        }
        if (desktop == null) normalizeDockEntries(root)
        return Bundle()
    }

    private fun workspacePath(): Path = ensureDirectory(launchRoot().resolve("workspaces")).resolve("layout.json")

    private fun workspace(): Bundle = Bundle().apply {
        putString("layout", readSharedFile(workspacePath(), MAX_LAYOUT_BYTES, "workspace layout"))
    }

    private fun desktopRoot(): Path = synchronized(desktopMigrationLock) {
        check(local.hasAccess()) { "Give InfiniFolder access to shared storage to open the desktop." }
        val infini = ensureDirectory(local.store.root.toPath().toRealPath().resolve("infini"))
        val launch = ensureDirectory(infini.resolve("launch"))
        val legacyRoot = infini.resolve("desktop")
        val root = launch.resolve("desktop")
        if (Files.isDirectory(legacyRoot, NOFOLLOW_LINKS) && Files.notExists(root, NOFOLLOW_LINKS)) {
            try {
                // Same-volume rename preserves workspaces and their desktop metadata as-is.
                Files.move(legacyRoot, root)
            } catch (_: FileAlreadyExistsException) {
                // A concurrent launcher created the new location; merge without replacing it.
            }
        }
        val destination = ensureDirectory(root)
        if (Files.isDirectory(legacyRoot, NOFOLLOW_LINKS)) {
            migrateLegacyDesktopContents(legacyRoot, destination)
        }
        destination
    }

    /** Move old workspaces into Launch without overwriting a workspace created at the new path. */
    private fun migrateLegacyDesktopContents(legacyRoot: Path, destination: Path) {
        if (legacyRoot.toRealPath() != legacyRoot) return
        val legacyActivePath = legacyRoot.resolve(".active")
        val legacyActive = if (Files.isRegularFile(legacyActivePath, NOFOLLOW_LINKS)) {
            runCatching { readBounded(legacyActivePath, 1024)?.trim() }.getOrNull()
        } else null
        val movedNames = mutableMapOf<String, String>()
        val workspaces = Files.newDirectoryStream(legacyRoot).use { entries ->
            entries.filter { path ->
                path.fileName.toString() != ".active" &&
                    !path.fileName.toString().startsWith(".") &&
                    Files.isDirectory(path, NOFOLLOW_LINKS) && path.toRealPath() == path
            }.sortedBy { it.fileName.toString().lowercase(java.util.Locale.ROOT) }
        }
        for (workspace in workspaces) {
            val oldName = workspace.fileName.toString()
            if (runCatching { requireDesktopName(oldName) }.isFailure) continue
            val name = if (Files.notExists(destination.resolve(oldName), NOFOLLOW_LINKS)) oldName
                else uniqueMigratedDesktopName(destination, oldName)
            Files.move(workspace, destination.resolve(name))
            movedNames[oldName] = name
        }

        val activePath = destination.resolve(".active")
        val mappedLegacyActive = legacyActive?.let { oldName ->
            movedNames[oldName] ?: oldName.takeIf { candidate ->
                runCatching { requireDesktopName(candidate) }.isSuccess &&
                    Files.isDirectory(destination.resolve(candidate), NOFOLLOW_LINKS)
            } ?: runCatching {
                Files.newDirectoryStream(destination).use { matches ->
                    matches.firstOrNull {
                        it.fileName.toString().startsWith("$oldName (imported") &&
                            Files.isDirectory(it, NOFOLLOW_LINKS)
                    }?.fileName?.toString()
                }
            }.getOrNull()
        }
        if (Files.notExists(activePath, NOFOLLOW_LINKS) && !mappedLegacyActive.isNullOrBlank()) {
            runCatching {
                Files.write(activePath, mappedLegacyActive.toByteArray(Charsets.UTF_8), CREATE_NEW, WRITE)
            }
        }
        if (Files.isRegularFile(activePath, NOFOLLOW_LINKS)) {
            if (mappedLegacyActive != null && Files.isRegularFile(legacyActivePath, NOFOLLOW_LINKS)) {
                Files.deleteIfExists(legacyActivePath)
            }
            // Leave any unexpected root files in place; remove only a fully drained legacy folder.
            runCatching { Files.delete(legacyRoot) }
        }
    }

    private fun uniqueMigratedDesktopName(root: Path, original: String): String {
        for (index in 1..10_000) {
            val suffix = if (index == 1) " (imported)" else " (imported $index)"
            val base = original.take((120 - suffix.length).coerceAtLeast(1)).trimEnd().ifBlank { "Workspace" }
            val candidate = base + suffix
            if (Files.notExists(root.resolve(candidate), NOFOLLOW_LINKS)) return candidate
        }
        error("Could not preserve a legacy workspace because its name is already in use.")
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
        if (LauncherFileDrags.attached) runCatching { watchDesktopDirectory(name) }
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
            val legacyFolder = legacyDesktopFolderTarget(filename, link)
            val target = link?.targetUri?.let(Uri::parse)
            val pkg = when {
                legacyFolder != null || target == null -> null
                AppsUri.isAppUri(target) -> AppsUri.getPackageName(target)?.takeUnless { it == app.packageName }
                else -> null
            }
            Bundle().apply {
                putString("name", filename)
                putString("label", link?.displayNameOverride?.take(200)?.takeIf(String::isNotBlank) ?: filename)
                putString("mime", com.infinifolder.mime.MimeRegistry.guess(filename))
                putBoolean("folder", Files.isDirectory(file, NOFOLLOW_LINKS) || link?.targetIsDirectory == true ||
                    legacyFolder != null)
                putBoolean("isLink", Files.isSymbolicLink(file) || ShortcutInfo.isShortcut(
                    filename, com.infinifolder.mime.MimeRegistry.guess(filename)))
                putString("package", pkg)
                putBoolean("missingProgram", pkg?.let { packageName ->
                    runCatching { app.packageManager.getApplicationInfo(packageName, 0) }.isFailure
                } ?: false)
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
            putString("directoryUri", local.uriFor(directory.toFile()).toString())
            putString("layout", layout)
            putStringArrayList("workspaces", ArrayList(names))
            putParcelableArrayList("launchers", ArrayList(launchers))
        }
    }

    /** Refreshes badges on existing desktop tiles without resolving their artwork or layout. */
    private fun desktopNotificationCounts(args: Bundle): Bundle {
        val directory = desktopDirectory(requireNotNull(args.getString("name")))
        val entries = Files.newDirectoryStream(directory).use { children ->
            children.asSequence().filter(::isDesktopEntry).take(MAX_DESKTOP_ENTRIES).toList()
        }
        val counts = AppNotificationBadges.counts(app, true, entries.map { path ->
            local.uriFor(path.toFile()) to Files.isDirectory(path, NOFOLLOW_LINKS)
        })
        return Bundle().apply {
            putStringArrayList("entries", ArrayList(entries.map { it.fileName.toString() }))
            putIntArray("counts", counts)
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
        if (args.getBoolean("searchHigherAuthority")) {
            com.infinifolder.preview.AuthoritativeIconCache.markForRescan(
                listOf(entry.uri), com.infinifolder.preview.IconAuthority.EXPLICIT_OVERRIDE,
            )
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
            putInt("notificationCount", AppNotificationBadges.count(app, true, entry.uri, entry.metadata.isDirectory))
            icon?.let { putParcelable("icon", it) }
        }
    }

    private fun createDesktopLink(args: Bundle): Bundle {
        val directory = desktopDirectory(requireNotNull(args.getString("name")))
        val source = Uri.parse(requireNotNull(args.getString("uri")))
        val target = local.uriFor(directory.toFile())
        val created = createFileShortcut(source, target, allowAncestor = true) { requireDesktopRoom(directory) }
        LauncherFileDrags.notifyHomeChanged()
        return Bundle().apply { putString("entry", created.metadata.name) }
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

    @Suppress("DEPRECATION") // Keep the watcher compatible with the app's minimum Android version.
    @Synchronized
    private fun watchDesktopDirectory(name: String) {
        val directory = desktopDirectory(name)
        if (observedDesktopDirectory == directory && desktopObserver != null) return
        stopObservingDesktop()
        val selfEvents = FileObserver.DELETE_SELF or FileObserver.MOVE_SELF
        val events = FileObserver.CREATE or FileObserver.MOVED_TO or FileObserver.DELETE or
            FileObserver.MOVED_FROM or FileObserver.CLOSE_WRITE or FileObserver.ATTRIB or selfEvents
        val observer = object : FileObserver(directory.toFile(), events) {
            override fun onEvent(event: Int, path: String?) {
                val replaced = event and selfEvents != 0
                if (!replaced && path != null && !isWatchedDesktopEntry(path)) return
                desktopObserverHandler.post {
                    if (desktopObserver !== this) return@post
                    if (replaced) stopObservingDesktop()
                    desktopObserverHandler.removeCallbacks(refreshObservedDesktop)
                    desktopObserverHandler.postDelayed(refreshObservedDesktop, 200L)
                }
            }
        }
        observedDesktopDirectory = directory
        desktopObserver = observer
        try {
            observer.startWatching()
        } catch (failure: RuntimeException) {
            desktopObserver = null
            observedDesktopDirectory = null
            throw failure
        }
    }

    private fun isWatchedDesktopEntry(name: String): Boolean =
        name != DESKTOP_CONFIG && name != ".desktop.xml" &&
            !(name.startsWith(".infinilaunch-") && name.endsWith(".tmp"))

    @Synchronized
    private fun stopObservingDesktop() {
        desktopObserver?.stopWatching()
        desktopObserver = null
        observedDesktopDirectory = null
        desktopObserverHandler.removeCallbacks(refreshObservedDesktop)
    }

    private fun legacyDesktopFolderTarget(filename: String, link: ShortcutInfo?): Uri? {
        // Older pins stored the shortcut publisher's package instead of the storage destination.
        val location = BrowserLocations.forKey("internal_shared") ?: return null
        if (link?.displayNameOverride != location.title ||
            link.targetUri != AppsUri.appUri(app.packageName, "").toString()
        ) return null
        val stem = "${location.title} (${app.packageName})"
        val name = filename.removeSuffix(".iflink")
        val suffix = name.removePrefix("$stem (").removeSuffix(")")
        if (name != stem && (suffix.toIntOrNull()?.let { it >= 2 && name == "$stem ($it)" } != true)) return null
        return local.rootUri
    }

    private fun openDesktopEntry(args: Bundle): Bundle {
        val directory = desktopDirectory(requireNotNull(args.getString("name")))
        val filename = args.getString("entry")
        if (filename == null) return openSelection(local.uriFor(directory.toFile()), "")
        val entryPath = desktopChild(directory, filename)
        val source = local.uriFor(entryPath.toFile())
        if (filename.endsWith(".iflink") && Files.isRegularFile(entryPath, NOFOLLOW_LINKS)) {
            val shortcut = runCatching {
                readBounded(entryPath, FileShortcut.MAX_BYTES)?.let(ShortcutInfo::fromJson)
            }.getOrNull()
            legacyDesktopFolderTarget(filename, shortcut)?.let { return openSelection(it, "") }
        }
        val target = resolveOpenTarget(source)
        if (AppsUri.isAppUri(target)) {
            StorageRuntime.get(app).provider.refForUri(target)?.let { ResourceUsageHistory.record(app, it) }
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
        if (resource.metadata.isDirectory) {
            ResourceUsageHistory.record(app, ref)
            return openSelection(source, "")
        }
        return launchDesktopFile(resource)
    }

    /** Open a desktop file in its viewer without first displaying Folder's browser. */
    private fun launchDesktopFile(entry: ResourceEntry): Bundle {
        ResourceUsageHistory.record(app, entry.ref)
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
        putInt("version", PROTOCOL_VERSION)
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
                io.github.gretchycat.infiniselect.StorageAccess.openRead(app, entry.uri)?.use { input ->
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
        LauncherFileDrags.refreshFloating()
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
            val dockTree = dockRoot().toRealPath()
            val destinationPath = local.refForUri(destination)?.let {
                runCatching { local.fileFor(destination).toPath().toRealPath() }.getOrNull()
            }
            if (args.getBoolean("createDockShortcutForNonLinks") &&
                destinationPath == dockTree && !isStorageLink(source)
            ) {
                val link = createFileShortcut(source, destination)
                val linkPath = local.fileFor(link.uri).toPath()
                insertDockEntry(dockTree, linkPath, target?.dockPosition)
                LauncherFileDrags.refreshFloating()
                return Bundle().apply { putBoolean("desktopChanged", true) }
            }
            val moved = moveManagedItem(
                source,
                destination,
                beforeMove = { destinationPath ->
                    if (destinationTree == desktopTree &&
                        destinationPath.parent?.toRealPath() == desktopTree
                    ) requireDesktopRoom(destinationPath)
                },
                dockPosition = target?.dockPosition,
            )
            if (moved != null) {
                local.refForUri(source)?.let { clearDesktopPlacement(local.fileFor(source).toPath(), moved) }
                LauncherFileDrags.refreshFloating()
                return Bundle().apply { putBoolean("desktopChanged", true) }
            }
            // An outside drop into the desktop tree adds a link. Other Folder
            // browser destinations retain InfiniFolder's normal transfer behavior.
            if (destinationTree == desktopTree) {
                createFileShortcut(source, destination) {
                    val destinationPath = local.fileFor(destination).toPath()
                    if (destinationPath.parent?.toRealPath() == desktopTree) requireDesktopRoom(destinationPath)
                }
                LauncherFileDrags.refreshFloating()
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
        val columnOffsetHalf = args.getInt("columnOffsetHalf", 0)
        val rowOffsetHalf = args.getInt("rowOffsetHalf", 0)
        val desktopEntry = args.getString("entry")
        if (desktopEntry != null) {
            desktopChild(directory, desktopEntry)
            saveDesktopDrop(path, expected, layout, desktopEntry, column, row, columnOffsetHalf, rowOffsetHalf)
            return Bundle().apply { putBoolean("desktopChanged", true) }
        }
        val moved = moveManagedItem(source, destination, beforeMove = { requireDesktopRoom(directory) })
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
        saveDesktopDrop(path, expected, layout, target.name, column, row, columnOffsetHalf, rowOffsetHalf)
        LauncherFileDrags.refreshFloating()
        return Bundle().apply { putBoolean("desktopChanged", true) }
    }

    private fun isStorageLink(uri: Uri): Boolean = runCatching {
        val provider = StorageRuntime.get(app).provider
        val ref = provider.refForUri(uri) ?: return@runCatching false
        val entry = (provider.stat(ref) as? ProviderResult.Success)?.value ?: return@runCatching false
        LinkResolver.kind(entry.metadata) != null
    }.getOrDefault(false)

    private fun insertDockEntry(directory: Path, entry: Path, position: Int?) {
        val dock = directory.toRealPath()
        val realEntry = entry.toRealPath()
        require(realEntry.parent == dock) { "The new link is not directly inside the dock." }
        val entries = visibleDockEntries(directory).toMutableList()
        val entryPath = entry.toAbsolutePath().normalize()
        val index = entries.indexOfFirst { it.toAbsolutePath().normalize() == entryPath }
        check(index >= 0) { "The new dock link is no longer available." }
        val item = entries.removeAt(index)
        entries.add(position?.coerceIn(0, entries.size) ?: entries.size, item)
        normalizeDockEntries(directory, entries)
    }

    /** Moves only between InfiniLaunch-managed trees; other Folder drops keep Folder's policy. */
    private fun moveManagedItem(
        source: Uri,
        destination: Uri,
        beforeMove: (Path) -> Unit = {},
        dockPosition: Int? = null,
    ): Path? {
        if (local.refForUri(source) == null || local.refForUri(destination) == null) return null
        val sourcePath = local.fileFor(source).toPath().toAbsolutePath().normalize()
        val requestedDestination = local.fileFor(destination).toPath().toAbsolutePath().normalize()
        val sourceTree = managedTreeFor(sourcePath) ?: return null
        val destinationTree = managedTreeFor(requestedDestination) ?: return null
        val programsTree = programsRoot().toRealPath()
        val desktopTree = desktopRoot().toRealPath()
        val dockTree = dockRoot().toRealPath()
        check(sourceTree == programsTree || sourceTree == desktopTree || sourceTree == dockTree)
        check(destinationTree == programsTree || destinationTree == desktopTree || destinationTree == dockTree)
        val sourceReal = sourcePath.toRealPath()
        val destinationDirectory = requestedDestination.toRealPath()
        require(Files.isDirectory(destinationDirectory, NOFOLLOW_LINKS)) { "The drop destination is not a folder." }
        if (Files.isDirectory(sourcePath, NOFOLLOW_LINKS)) {
            check(!destinationDirectory.startsWith(sourceReal)) {
                "A folder cannot be moved into itself or its subfolders."
            }
        }
        val dockingAtRoot = destinationDirectory == dockTree
        if (sourceReal.parent == destinationDirectory) {
            if (dockingAtRoot && dockPosition != null) {
                val entries = visibleDockEntries(dockTree).toMutableList()
                val sourceIndex = entries.indexOfFirst { it.toRealPath() == sourceReal }
                if (sourceIndex >= 0) {
                    val item = entries.removeAt(sourceIndex)
                    val targetIndex = (dockPosition - if (dockPosition > sourceIndex) 1 else 0)
                        .coerceIn(0, entries.size)
                    entries.add(targetIndex, item)
                    if (targetIndex != sourceIndex) {
                        normalizeDockEntries(dockTree, entries)
                        return dockTree.resolve(orderedDockName(targetIndex + 1, sourcePath.fileName.toString()))
                    }
                }
            }
            return sourcePath
        }
        beforeMove(destinationDirectory)
        val targetName = if (dockingAtRoot) {
            dockAppendName(destinationDirectory, sourcePath.fileName.toString())
        } else uniqueMoveName(destinationDirectory, sourcePath.fileName.toString())
        val target = destinationDirectory.resolve(targetName)
        Files.move(sourcePath, target)
        if (dockingAtRoot) {
            val entries = visibleDockEntries(dockTree).toMutableList()
            val inserted = entries.indexOfFirst { it.toRealPath() == target.toRealPath() }
            if (inserted >= 0) {
                val item = entries.removeAt(inserted)
                entries.add(dockPosition?.coerceIn(0, entries.size) ?: entries.size, item)
            }
            normalizeDockEntries(dockTree, entries)
            return dockTree.resolve(orderedDockName(entries.indexOf(target) + 1, sourcePath.fileName.toString()))
        }
        if (sourceReal.parent == dockTree) normalizeDockEntries(dockTree)
        return target
    }

    private fun uniqueMoveName(directory: Path, originalName: String): String {
        if (!Files.exists(directory.resolve(originalName), NOFOLLOW_LINKS)) return originalName
        val dot = originalName.lastIndexOf('.').takeIf { it > 0 } ?: originalName.length
        val stem = originalName.substring(0, dot)
        val suffix = originalName.substring(dot)
        var index = 2
        while (true) {
            val candidate = "$stem ($index)$suffix"
            if (!Files.exists(directory.resolve(candidate), NOFOLLOW_LINKS)) return candidate
            index++
        }
    }

    private fun managedTreeFor(path: Path): Path? {
        if (!Files.exists(path, NOFOLLOW_LINKS) || Files.isSymbolicLink(path)) return null
        val real = path.toRealPath()
        return listOf(programsRoot().toRealPath(), desktopRoot().toRealPath(), dockRoot().toRealPath())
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
        reference: Uri,
        destination: Uri,
        allowAncestor: Boolean = false,
        pinnedLabel: String? = null,
        pinnedIcon: String? = null,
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

        val source = StorageDocumentsProvider.resolveReference(app, reference)
            ?: error("This item's storage reference is unavailable.")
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
        val targetUri = StorageDocumentsProvider.resolveReference(app, resolved?.uri ?: original?.uri ?: source)
            ?: error("This shortcut's storage reference is unavailable.")
        val browserLocation = BrowserLocations.find(targetUri)
        val targetEntry = if (resolved == null) original else resolved.entry
        val label = pinnedLabel ?: resolved?.name?.takeIf { it.isNotBlank() }
            ?: browserLocation?.title
            ?: targetEntry?.metadata?.name?.takeIf { it.isNotBlank() }
            ?: targetUri.lastPathSegment?.takeIf { it.isNotBlank() }
            ?: "Item"
        val shortcut = FileShortcut(
            targetUri = targetUri.toString(),
            displayName = label,
            mimeType = if (browserLocation != null) "vnd.android.document/directory"
                else resolved?.mime ?: targetEntry?.metadata?.mimeType ?: "application/octet-stream",
            targetIsDirectory = browserLocation != null || targetEntry?.metadata?.isDirectory == true,
        )
        if (targetEntry?.metadata?.isDirectory == true && local.refForUri(targetUri) != null &&
            local.refForUri(destination) != null
        ) {
            val sourceFolder = local.fileFor(targetUri).toPath().toRealPath()
            val destinationFolder = local.fileFor(destination).toPath().toRealPath()
            check(destinationFolder != sourceFolder && (allowAncestor || !destinationFolder.startsWith(sourceFolder))) {
                "A folder cannot contain a link to itself or one of its parent folders."
            }
        }

        if (pinnedLabel == null) {
            val existingEntries = when (val result = provider.list(parent)) {
                is ProviderResult.Success -> result.value
                is ProviderResult.Failure -> throw IOException(result.message, result.cause)
                is ProviderResult.Unsupported -> error("InfiniFolder cannot list the destination folder.")
            }
            existingEntries.firstOrNull { entry ->
                entry.metadata.name.endsWith(".iflink", ignoreCase = true) && !entry.metadata.isDirectory &&
                    readShortcut(provider, entry)?.targetUri == shortcut.targetUri
            }?.let { return it }
        }

        beforeCreate()
        val filename = uniqueLinkName(local.fileFor(destination).toPath(), safeLinkFileName(label))
        val created = when (val result = provider.createFile(parent, filename, FileShortcut.MIME)) {
            is ProviderResult.Success -> result.value
            is ProviderResult.Failure -> throw IOException(result.message, result.cause)
            is ProviderResult.Unsupported -> error("InfiniFolder cannot create a link in this folder.")
        }
        try {
            when (val result = provider.openWrite(created.ref)) {
                is ProviderResult.Success -> result.value.use { stream ->
                    val encoded = shortcut.encode()
                    val payload = if (pinnedIcon == null) encoded else JSONObject(encoded).put("iconBase64", pinnedIcon).toString(2)
                    stream.write(payload.toByteArray(Charsets.UTF_8))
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

    private fun saveDesktopDrop(
        path: Path,
        expected: String?,
        layout: String,
        filename: String,
        column: Int,
        row: Int,
        columnOffsetHalf: Int = 0,
        rowOffsetHalf: Int = 0,
    ) {
        require(columnOffsetHalf in 0..1 && rowOffsetHalf in 0..1) { "Invalid half-cell placement." }
        val document = JSONObject(layout)
        val previous = document.getJSONArray("launchers")
        val launchers = JSONArray()
        for (index in 0 until previous.length()) {
            val entry = previous.getJSONObject(index)
            if (entry.getString("file") != filename) launchers.put(entry)
        }
        val placement = JSONObject().put("file", filename).put("column", column).put("row", row)
            .put("width", 1).put("height", 1)
        if (columnOffsetHalf != 0) placement.put("columnOffsetHalf", columnOffsetHalf)
        if (rowOffsetHalf != 0) placement.put("rowOffsetHalf", rowOffsetHalf)
        launchers.put(placement)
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
        require(document.getInt("version") in 1..WORKSPACE_LAYOUT_VERSION) { "Unsupported workspace layout" }
        val grid = document.optJSONObject("grid")
        require(!document.has("grid") || grid != null) { "Invalid workspace grid" }
        fun gridExtent(key: String, fallback: Int): Int {
            val raw = grid?.optLong(key, fallback.toLong()) ?: fallback.toLong()
            val fitted = raw.coerceAtLeast(1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            if (grid != null && raw != fitted.toLong()) grid.put(key, fitted)
            return fitted
        }
        val columns = gridExtent("columns", 6)
        val rows = gridExtent("rows", 4)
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
        fun checkPlacement(widget: JSONObject) {
            fun slotOffset(key: String, halfKey: String): Double {
                if (widget.has(key)) {
                    val value = widget.optDouble(key, 0.0)
                    return if (!value.isFinite()) 0.0 else value.coerceIn(0.0, 0.999999)
                }
                return widget.optInt(halfKey, 0).coerceIn(0, 1) / 2.0
            }
            fun number(key: String): Double {
                val value = widget.optDouble(key, Double.NaN)
                if (value.isFinite()) return value
                return if (key == "column" || key == "row") 0.0 else 1.0
            }
            fun resolvePosition(value: Double, extent: Int): Double =
                if (value < 0.0) extent + value else value
            fun resolveSize(value: Double): Double = value

            val columnOffset = slotOffset("columnOffsetSlots", "columnOffsetHalf")
            val rowOffset = slotOffset("rowOffsetSlots", "rowOffsetHalf")
            val widthOffset = slotOffset("widthOffsetSlots", "widthOffsetHalf")
            val heightOffset = slotOffset("heightOffsetSlots", "heightOffsetHalf")
            val column = resolvePosition(number("column") + columnOffset, columns)
            val row = resolvePosition(number("row") + rowOffset, rows)
            val width = resolveSize(number("width") + widthOffset)
            val height = resolveSize(number("height") + heightOffset)
            fun fitSpan(value: Double, extent: Int): Double = when {
                value.isNaN() || value <= 0.5 -> 0.5
                value >= extent -> extent.toDouble()
                else -> value
            }
            fun fitPosition(value: Double, max: Double): Double = when {
                value.isNaN() || value <= 0.0 -> 0.0
                value >= max -> max
                else -> value
            }
            val fittedWidth = fitSpan(width, columns)
            val fittedHeight = fitSpan(height, rows)
            val fittedColumn = fitPosition(column, (columns - fittedWidth).coerceAtLeast(0.0))
            val fittedRow = fitPosition(row, (rows - fittedHeight).coerceAtLeast(0.0))
            listOf("column", "row", "width", "height").forEach { widget.remove("${it}ScreenFraction") }
            if (fittedColumn != column || fittedRow != row || fittedWidth != width || fittedHeight != height) {
                fun storeAbsolute(key: String, offsetKey: String, halfKey: String, value: Double) {
                    val whole = kotlin.math.floor(value).toLong()
                    val fraction = value - whole
                    widget.put(key, whole)
                    if (fraction > 0.0000001) widget.put(offsetKey, fraction) else widget.remove(offsetKey)
                    widget.remove(halfKey)
                    widget.remove("${key}ScreenFraction")
                }
                storeAbsolute("column", "columnOffsetSlots", "columnOffsetHalf", fittedColumn)
                storeAbsolute("row", "rowOffsetSlots", "rowOffsetHalf", fittedRow)
                storeAbsolute("width", "widthOffsetSlots", "widthOffsetHalf", fittedWidth)
                storeAbsolute("height", "heightOffsetSlots", "heightOffsetHalf", fittedHeight)
            }
        }
        for (index in 0 until widgets.length()) {
            val widget = widgets.getJSONObject(index)
            val type = widget.getString("type")
            if (type == "programs" || type == "clock") require(seen.add(type)) { "Duplicate workspace widget type" }
            when (type) {
                "programs", "app-widget" -> {
                    checkPlacement(widget)
                    if (type == "app-widget") {
                        require(++hostedCount <= 12) { "Too many application widgets" }
                        checkBinding(widget)
                    }
                }
                "clock" -> {
                    if (widget.has("binding")) checkBinding(widget)
                    if (grid != null || widget.has("column")) checkPlacement(widget)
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
                    '/' !in filename && filenames.add(filename))
                checkPlacement(entry)
            }
        }
        val normalizedLayout = document.toString()
        replaceSharedFile(path, expected, normalizedLayout.toByteArray(Charsets.UTF_8), MAX_LAYOUT_BYTES, "workspace layout")
        return Bundle().apply { putString("layout", normalizedLayout) }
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
        ensureProgramsSort(root)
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
            else installed.values.filter { item ->
                !item.isSystemPackage && item.installedAt > previous.cutoff && item.installedAt <= cutoff
            }.map { it.packageName }
        val pendingPackages = (previous?.pending?.packages.orEmpty() + newPackages)
            .distinct()
            .filter { installed[it]?.isSystemPackage == false }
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
        check(packages.isNotEmpty()) { "Android did not return an installed app inventory" }
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val launcherActivities = if (Build.VERSION.SDK_INT >= 33) {
            pm.queryIntentActivities(launcherIntent, PackageManager.ResolveInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(launcherIntent, 0)
        }
        val launcherPackages = launcherActivities.mapNotNullTo(mutableSetOf()) { activity ->
            activity.activityInfo?.takeIf { it.exported }?.packageName
        }
        val systemFlags = ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
        return packages.mapNotNull { pkg ->
            val info = requireNotNull(pkg.applicationInfo) { "Android returned incomplete package information" }
            val isSystemPackage = info.flags and systemFlags != 0
            if (isSystemPackage && pkg.packageName !in launcherPackages) {
                return@mapNotNull null
            }
            val category = AppCategories.categorize(
                info.category,
                info.flags and ApplicationInfo.FLAG_IS_GAME != 0,
                isSystemFlag = isSystemPackage,
            )
            val name = runCatching { info.loadLabel(pm).toString() }.getOrNull()
                ?.takeUnless(String::isBlank) ?: pkg.packageName
            pkg.packageName to InstalledApp(
                pkg.packageName, name.take(MAX_LABEL_LENGTH), category, pkg.firstInstallTime, isSystemPackage,
            )
        }.toMap()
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
            // Older versions stamped generated app-category artwork into .icon.png.
            // Only remove an exact generated copy; explicit user artwork keeps priority.
            val icon = directory.resolve(".icon.png")
            if (!Files.isRegularFile(icon, NOFOLLOW_LINKS)) continue
            val generated = AppCategories.renderCategoryIconPng(directory.fileName.toString())
            if (Files.size(icon) == generated.size.toLong() && Files.readAllBytes(icon).contentEquals(generated)) {
                Files.delete(icon)
                ResourceIconSidecars.invalidateResources(setOf(local.uriFor(icon.toFile())))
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
                val safeLabel = safeLinkFileName(item.label.ifBlank { item.packageName })
                    .removeSuffix(".iflink").take(32)
                val safePackage = item.packageName.filter { it.isLetterOrDigit() || it == '.' || it == '_' || it == '-' }
                    .take(96).ifBlank { "app" }
                val baseName = "$safeLabel ($safePackage)"
                var filename = "$baseName.iflink"
                var target = directory.resolve(filename)
                var suffix = 2
                var alreadyPresent = false
                while (Files.exists(target, NOFOLLOW_LINKS)) {
                    if (Files.isRegularFile(target, NOFOLLOW_LINKS) && appLinkPackage(target) == item.packageName) {
                        alreadyPresent = true
                        break
                    }
                    filename = "$baseName ($suffix).iflink"
                    target = directory.resolve(filename)
                    suffix++
                }
                if (alreadyPresent) continue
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
            require(json.getInt("version") == CHECKPOINT_VERSION)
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
            put("version", CHECKPOINT_VERSION)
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
            """<folder version="1" layout="horizontal" slotWidthDp="72" dockHeightDp="100" backgroundColor="#FF42243D" backgroundAlpha="0.30" borderColor="#FFBAD8E4" borderAlpha="0.50" borderWidthDp="1" directoryIcons="category" animateMoves="true"/>"""
        private val LEGACY_DOCK_LAYOUTS = listOf(
            """<folder version="1" layout="horizontal" slotWidthDp="72" dockHeightDp="100" backgroundColor="#FF42243D" backgroundAlpha="0.30" borderColor="#FFBAD8E4" borderAlpha="0.50" borderWidthDp="1" animateMoves="true"/>""",
            """<folder version="1" layout="horizontal" visibleIcons="auto" dockHeightDp="100" backgroundAlpha="0.20" animateMoves="true"/>""",
            """<folder version="1" layout="horizontal" visibleIcons="5" dockHeightDp="78" backgroundAlpha="0.20" animateMoves="true"/>""",
            """<folder version="1" layout="horizontal" visibleIcons="5" backgroundAlpha="0.70"/>""",
            """<folder version="1" layout="horizontal" visibleIcons="5" backgroundAlpha="0.20"/>""",
            """<folder version="1" layout="horizontal" visibleIcons="5" backgroundAlpha="0.70" animateMoves="true"/>""",
            """<folder version="1" layout="horizontal" visibleIcons="5" backgroundAlpha="0.20" animateMoves="true"/>""",
        )
        private const val MAX_DOCK_LAYOUT_BYTES = 4096
        private val launchRequest = AtomicInteger()
        const val PROTOCOL_VERSION = 2
        private const val CHECKPOINT_VERSION = 2
        private const val MAX_TREE_ENTRIES = 100_000
        private const val MAX_TREE_DEPTH = 128
        private const val MAX_LABEL_LENGTH = 200
        private const val MAX_CATEGORY_LENGTH = 4096
        private const val MAX_NOTICE_CHARACTERS = 160_000
        private const val MIN_DOCK_SLOT_DP = 32
        private const val MAX_DOCK_SLOT_DP = 192
        private const val DEFAULT_DOCK_SLOT_WIDTH_DP = 72
        private const val WORKSPACE_LAYOUT_VERSION = 2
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
