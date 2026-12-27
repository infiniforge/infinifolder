package com.infinifolder

import android.app.AlertDialog
import android.content.Context
import android.net.Uri
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.content.res.ColorStateList
import androidx.core.view.SoftwareKeyboardControllerCompat
import com.infinifolder.DesktopTransferRequests
import com.infinifolder.archive.ArchiveFormats
import com.infinifolder.archive.ArchiveUri
import com.infinifolder.model.ProviderResult
import com.infinifolder.model.ResourceEntry
import com.infinifolder.model.ResourceRef
import com.infinifolder.storage.StorageRuntime
import com.infinifolder.overlay.LauncherFileDrags
import com.infinifolder.theme.ThemeManager
import com.infinifolder.shortcut.ShortcutInfo
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal data class StorageSearchHit(
    val entry: ResourceEntry,
    val parentUri: Uri,
    /** Path relative to the directory where the search started. */
    val parentPath: String,
    val displayName: String? = null,
)

internal data class StorageSearchOutcome(
    val hits: List<StorageSearchHit>,
    val foldersVisited: Int,
    val entriesVisited: Int,
    val inaccessibleFolders: Int,
    val cancelled: Boolean,
)

/** Ephemeral virtual directories that present search hits in the normal browser list. */
internal object SearchResultsDirectory {
    const val SCHEME = "infinifolder-search"
    data class Snapshot(val sourceUri: Uri, val query: String, val outcome: StorageSearchOutcome)
    private val snapshots = ConcurrentHashMap<String, Snapshot>()

    fun publish(sourceUri: Uri, query: String, outcome: StorageSearchOutcome): Uri {
        val id = UUID.randomUUID().toString()
        snapshots[id] = Snapshot(sourceUri, query, outcome)
        if (snapshots.size > 24) {
            val excess = snapshots.size - 24
            snapshots.keys.take(excess).forEach(snapshots::remove)
        }
        return Uri.Builder().scheme(SCHEME).authority("results").appendPath(id).build()
    }

    fun owns(uri: Uri): Boolean = uri.scheme.equals(SCHEME, ignoreCase = true)
    fun snapshot(uri: Uri): Snapshot? = if (owns(uri)) snapshots[uri.lastPathSegment] else null
    fun entries(uri: Uri): List<ResourceEntry> = snapshot(uri)?.outcome?.hits?.map { it.entry }.orEmpty()
    fun displayName(uri: Uri): String? = snapshot(uri)?.let { "Search results: ${it.query}" }
}

/** Searches provider-backed folders and, optionally, verified archive and filesystem-image roots. */
internal class StorageSearch(private val runtime: StorageRuntime) {
    private data class Folder(val ref: ResourceRef, val uri: Uri, val path: String)

    fun search(
        rootUri: Uri,
        query: String,
        traverseContainers: Boolean,
        cancelled: AtomicBoolean,
        onProgress: (folders: Int, entries: Int) -> Unit = { _, _ -> },
    ): StorageSearchOutcome {
        val rootRef = runtime.provider.refForUri(rootUri)
            ?: return StorageSearchOutcome(emptyList(), 0, 0, 1, false)
        val queue = ArrayDeque<Folder>()
        queue.add(Folder(rootRef, rootUri, ""))
        val visited = hashSetOf(rootUri.toString())
        val hits = mutableListOf<StorageSearchHit>()
        var foldersVisited = 0
        var entriesVisited = 0
        var inaccessible = 0
        var wasCancelled = false

        fun checkCancelled() {
            if (cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedException()
        }

        try {
            while (queue.isNotEmpty()) {
                checkCancelled()
                val folder = queue.removeFirst()
                foldersVisited++
                val children = when (val listing = runtime.provider.list(folder.ref)) {
                    is ProviderResult.Success -> listing.value
                    else -> {
                        inaccessible++
                        if (foldersVisited % 16 == 0) onProgress(foldersVisited, entriesVisited)
                        continue
                    }
                }
                for (entry in children) {
                    checkCancelled()
                    entriesVisited++
                    val name = entry.metadata.name
                    val linkDisplayName = readShortcutDisplayName(entry)
                    val matches = nameMatches(name, query) ||
                        (linkDisplayName != null && nameMatches(linkDisplayName, query))
                    if (matches) hits += StorageSearchHit(entry, folder.uri, folder.path, linkDisplayName)

                    if (entry.metadata.isDirectory && !entry.metadata.isSymbolicLink) {
                        val key = entry.uri.toString()
                        if (visited.add(key)) queue.add(Folder(entry.ref, entry.uri, childPath(folder.path, name)))
                        continue
                    }
                    if (!traverseContainers || !isContainerCandidate(entry)) continue
                    // Extensions and MIME types are only hints. The existing Vault reader
                    // must successfully identify and list a candidate before it is traversed.
                    if (!ContainerNavigation.verify(runtime, entry)) continue
                    val containerUri = runCatching { ArchiveUri.toArchiveUri(entry.uri) }.getOrNull() ?: continue
                    val containerRef = runtime.provider.refForUri(containerUri) ?: continue
                    val key = containerUri.toString()
                    if (visited.add(key)) queue.add(Folder(containerRef, containerUri, "${childPath(folder.path, name)}!"))
                }
                if (foldersVisited % 16 == 0) onProgress(foldersVisited, entriesVisited)
            }
        } catch (_: InterruptedException) {
            wasCancelled = true
        } catch (_: java.io.InterruptedIOException) {
            wasCancelled = true
        }
        return StorageSearchOutcome(hits, foldersVisited, entriesVisited, inaccessible, wasCancelled)
    }

    private fun readShortcutDisplayName(entry: ResourceEntry): String? {
        val name = entry.metadata.name
        val mime = entry.metadata.mimeType
        if (!name.endsWith(ShortcutInfo.SHORTCUT_EXTENSION, ignoreCase = true) &&
            mime != ShortcutInfo.SHORTCUT_MIME) return null
        return try {
            val stream = (runtime.provider.openRead(entry.ref) as? ProviderResult.Success)?.value ?: return null
            stream.use { input ->
                val bytes = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (bytes.size() + count > MAX_SHORTCUT_BYTES) return null
                    bytes.write(buffer, 0, count)
                }
                ShortcutInfo.fromJson(bytes.toString(Charsets.UTF_8.name()))
                    ?.displayNameOverride?.takeIf(String::isNotBlank)
            }
        } catch (error: java.io.InterruptedIOException) {
            throw error
        } catch (_: Exception) {
            null
        }
    }

    /** Plain text matches anywhere; `*` switches to a whole-name wildcard pattern. */
    private fun nameMatches(value: String, query: String): Boolean {
        if (!query.contains('*')) return value.contains(query, ignoreCase = true)
        var valueIndex = 0
        var patternIndex = 0
        var lastStar = -1
        var retryValueIndex = -1
        while (valueIndex < value.length) {
            if (patternIndex < query.length && query[patternIndex] == '*') {
                lastStar = patternIndex++
                retryValueIndex = valueIndex
            } else if (patternIndex < query.length &&
                value[valueIndex].equals(query[patternIndex], ignoreCase = true)) {
                valueIndex++
                patternIndex++
            } else if (lastStar >= 0) {
                patternIndex = lastStar + 1
                valueIndex = ++retryValueIndex
            } else return false
        }
        while (patternIndex < query.length && query[patternIndex] == '*') patternIndex++
        return patternIndex == query.length
    }

    private fun isContainerCandidate(entry: ResourceEntry): Boolean {
        if (entry.metadata.isDirectory || entry.metadata.isSymbolicLink ||
            com.infinifolder.apps.AppsUri.isAppUri(entry.uri)) return false
        val name = entry.metadata.name
        val mime = entry.metadata.mimeType
        return !ArchiveFormats.isPlaylist(name, mime) &&
            (ArchiveFormats.isArchive(name, mime) || ArchiveFormats.isDiscImage(name, mime))
    }

    private fun childPath(parent: String, name: String): String =
        if (parent.isEmpty()) name else "$parent/$name"

    private companion object {
        const val MAX_SHORTCUT_BYTES = 1024 * 1024
    }
}

/** Shared search UI for the main browser and its floating/embedded folder windows. */
internal object StorageSearchDialog {
    fun show(
        context: Context,
        runtime: StorageRuntime,
        rootUri: Uri,
        iconResolver: ResourceIconResolver,
        overlayWindow: Boolean = false,
        embeddedHost: FrameLayout? = null,
        launcherDragSurface: String? = null,
        onSearchVisibilityChanged: (Boolean) -> Unit = {},
        onOpen: (StorageSearchHit) -> Unit,
        onMove: (StorageSearchHit) -> Unit,
        onResults: (Uri, String) -> Unit,
    ) {
        val density = context.resources.displayMetrics.density
        val theme = ThemeManager.activeTheme
        fun dp(value: Int) = (value * density).toInt().coerceAtLeast(1)
        val hostHeight = embeddedHost?.height?.takeIf { it > 0 }
            ?: context.resources.displayMetrics.heightPixels
        // An embedded browser surface can sit entirely behind the IME, leaving no place
        // inside that clipped surface for its search UI. Use a window owned by Infinifolder
        // when overlay access is available so search can be positioned above the keyboard.
        val independentEmbeddedDialog = embeddedHost != null &&
            android.provider.Settings.canDrawOverlays(context)
        val usesDialogWindow = embeddedHost == null || independentEmbeddedDialog
        val searchViewportHeight = if (usesDialogWindow) {
            context.resources.displayMetrics.heightPixels
        } else hostHeight
        var searchActionButton: TextView? = null
        val queryInput = object : EditText(context) {
            private var openKeyboardOnFocus = true

            fun beginEditing() {
                requestFocus()
                showKeyboardWhenReady()
            }

            override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
                super.onWindowFocusChanged(hasWindowFocus)
                if (hasWindowFocus) showKeyboardWhenReady()
            }

            private fun showKeyboardWhenReady() {
                if (!openKeyboardOnFocus || !isFocused || !hasWindowFocus()) return
                openKeyboardOnFocus = false
                SoftwareKeyboardControllerCompat(this).show()
            }
        }.apply {
            hint = "Search names"
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setTextColor(theme.textPrimary)
            setHintTextColor(theme.textSecondary)
            backgroundTintList = ColorStateList.valueOf(theme.accent)
        }
        val traverseContainers = CheckBox(context).apply {
            text = "Traverse file system images and archives"
            isChecked = true
            setTextColor(theme.textPrimary)
            buttonTintList = ColorStateList.valueOf(theme.accent)
        }
        val status = TextView(context).apply {
            text = "Enter a name and press Enter or Search."
            textSize = 13f
            setTextColor(theme.textSecondary)
            setPadding(0, dp(6), 0, dp(6))
        }
        val resultRows = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val baseResultsMaxHeight = minOf(dp(320), (searchViewportHeight * if (usesDialogWindow) .45f else .32f).toInt())
            .coerceAtLeast(dp(if (usesDialogWindow) 100 else 48))
        var maxResultsHeight = baseResultsMaxHeight
        val resultsScroll = object : ScrollView(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val mode = View.MeasureSpec.getMode(heightMeasureSpec)
                val size = View.MeasureSpec.getSize(heightMeasureSpec)
                val capped = if (mode == View.MeasureSpec.UNSPECIFIED || size > maxResultsHeight)
                    View.MeasureSpec.makeMeasureSpec(maxResultsHeight, View.MeasureSpec.AT_MOST)
                else heightMeasureSpec
                super.onMeasure(widthMeasureSpec, capped)
            }
        }.apply {
            isFillViewport = false
            addView(resultRows, ViewGroup.LayoutParams(-1, -2))
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val horizontalPadding = dp(if (usesDialogWindow) 20 else 8)
            setPadding(horizontalPadding, 0, horizontalPadding, dp(4))
            addView(queryInput, LinearLayout.LayoutParams(-1, -2))
            addView(traverseContainers, LinearLayout.LayoutParams(-1, -2))
            addView(status, LinearLayout.LayoutParams(-1, -2))
            addView(resultsScroll, LinearLayout.LayoutParams(-1, -2))
        }
        val dialog = if (usesDialogWindow) {
            AlertDialog.Builder(context, if (theme.isDark) R.style.AppTheme_Dark else R.style.AppTheme)
                .setTitle("Search this folder")
                .setView(content)
                .setNegativeButton("Close", null)
                .setPositiveButton("Search", null)
                .create()
                .also {
                    if (overlayWindow || independentEmbeddedDialog) {
                        it.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
                    }
                }
        } else null

        fun updateResultsLimit(availableHeight: Int, outerChromeHeight: Int) {
            val fixedContentHeight = if (content.height > 0 && resultsScroll.height > 0) {
                (content.height - resultsScroll.height).coerceAtLeast(0)
            } else {
                queryInput.measuredHeight + traverseContainers.measuredHeight + status.measuredHeight + dp(16)
            }
            val availableForResults = (availableHeight - fixedContentHeight - outerChromeHeight - dp(12))
                .coerceAtLeast(dp(48))
            val updated = minOf(baseResultsMaxHeight, availableForResults)
            if (updated != maxResultsHeight) {
                maxResultsHeight = updated
                resultsScroll.requestLayout()
            }
        }

        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
        val dialogDismissed = AtomicBoolean(false)
        var searchVisibilityReported = false
        fun reportSearchVisibility(visible: Boolean) {
            if (searchVisibilityReported == visible) return
            searchVisibilityReported = visible
            onSearchVisibilityChanged(visible)
        }
        var inlineOverlay: FrameLayout? = null
        var inlineLayoutListener: ViewTreeObserver.OnGlobalLayoutListener? = null
        val dragVisibilityOwner = Any()
        var dragSourceHidden = false
        var searchHiddenForDrag = false
        var generation = 0
        var worker: Thread? = null
        var cancellation: AtomicBoolean? = null
        fun stopScan() {
            cancellation?.set(true)
            worker?.interrupt()
        }
        fun restoreDragSourceWindow() {
            if (!dragSourceHidden) return
            dragSourceHidden = false
            LauncherFileDrags.showDialog(dragVisibilityOwner, false)
        }
        fun isSearchOpen(): Boolean = dialog?.isShowing == true ||
            (embeddedHost != null && inlineOverlay?.parent === embeddedHost)
        fun closeSearch() {
            dialogDismissed.set(true)
            stopScan()
            reportSearchVisibility(false)
            if (dialog == null) SoftwareKeyboardControllerCompat(queryInput).hide()
            dialog?.dismiss()
            inlineLayoutListener?.let { listener ->
                embeddedHost?.viewTreeObserver?.takeIf { it.isAlive }?.removeOnGlobalLayoutListener(listener)
                inlineLayoutListener = null
            }
            inlineOverlay?.let { overlay ->
                embeddedHost?.takeIf { overlay.parent === it }?.removeView(overlay)
                inlineOverlay = null
            }
            restoreDragSourceWindow()
        }

        fun hideSearchForDrag() {
            if (searchHiddenForDrag) return
            searchHiddenForDrag = true
            if (launcherDragSurface == LauncherFileDrags.FLOATING) {
                // Let the launcher's drag preview sit above the floating browser window.
                LauncherFileDrags.showDialog(dragVisibilityOwner, true)
                dragSourceHidden = true
            }
            // Keep the initial touch target attached so it continues receiving motion events
            // after the search UI disappears. The launcher callback now owns the visible drag.
            dialog?.window?.let { window ->
                window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                window.setDimAmount(0f)
                window.decorView.alpha = 0f
            }
            inlineOverlay?.alpha = 0f
        }

        fun snapshotIcon(view: View): Bitmap? = runCatching {
            if (view.width <= 0 || view.height <= 0) return null
            val scale = minOf(1f, 120f / maxOf(view.width, view.height))
            Bitmap.createBitmap(
                (view.width * scale).toInt().coerceAtLeast(1),
                (view.height * scale).toInt().coerceAtLeast(1),
                Bitmap.Config.ARGB_8888,
            ).also { bitmap -> view.draw(Canvas(bitmap).apply { scale(scale, scale) }) }
        }.getOrNull()

        fun sendLauncherDrag(action: Int, view: View, event: MotionEvent, hit: StorageSearchHit, icon: Bitmap? = null) {
            val surface = when {
                independentEmbeddedDialog -> LauncherFileDrags.FLOATING
                else -> launcherDragSurface ?: return
            }
            val viewLocation = IntArray(2)
            view.getLocationOnScreen(viewLocation)
            val x: Float
            val y: Float
            if (surface == LauncherFileDrags.FLOATING) {
                // Independent search windows and floating-browser callbacks use screen
                // coordinates so the launcher can track the drag outside the widget.
                x = viewLocation[0] + event.x
                y = viewLocation[1] + event.y
            } else {
                val host = embeddedHost ?: return
                val hostLocation = IntArray(2)
                host.getLocationOnScreen(hostLocation)
                x = viewLocation[0] - hostLocation[0] + event.x
                y = viewLocation[1] - hostLocation[1] + event.y
            }
            val token = if (action == LauncherFileDrags.DROP) DesktopTransferRequests.registerDrag(hit.entry.uri) else null
            LauncherFileDrags.send(action, surface, x, y, token, icon)
        }

        fun runSearch(actionButton: TextView) {
            if (worker?.isAlive == true) {
                stopScan()
                actionButton.isEnabled = false
                status.text = "Stopping search…"
                return
            }
            val query = queryInput.text?.toString().orEmpty()
            if (query.isBlank()) {
                queryInput.error = "Enter a name to search for"
                return
            }
            queryInput.error = null
            SoftwareKeyboardControllerCompat(queryInput).hide()
            resultRows.removeAllViews()
            val token = ++generation
            val stop = AtomicBoolean(false)
            cancellation = stop
            actionButton.text = "Stop"
            actionButton.isEnabled = true
            status.text = "Searching…"
            val includeContainers = traverseContainers.isChecked
            worker = Thread({
                val outcome = StorageSearch(runtime).search(
                    rootUri,
                    query,
                    includeContainers,
                    stop,
                ) { folders, entries ->
                    mainHandler.post {
                        if (isSearchOpen() && token == generation) {
                            status.text = "Searching… $entries items in $folders folders"
                        }
                    }
                }
                mainHandler.post {
                    if (!isSearchOpen() || token != generation) return@post
                    worker = null
                    cancellation = null
                    actionButton.text = "Search"
                    actionButton.isEnabled = true
                    val summary = buildString {
                        append("${outcome.hits.size} matches • ${outcome.entriesVisited} items in ${outcome.foldersVisited} folders")
                        if (outcome.inaccessibleFolders > 0) append(" • ${outcome.inaccessibleFolders} folders could not be read")
                        if (outcome.cancelled) append(" • stopped")
                    }
                    status.text = summary
                    if (outcome.hits.isNotEmpty()) {
                        val resultsUri = SearchResultsDirectory.publish(rootUri, query, outcome)
                        val resultsName = SearchResultsDirectory.displayName(resultsUri) ?: "Search results"
                        closeSearch()
                        onResults(resultsUri, resultsName)
                        return@post
                    }
                    if (outcome.hits.isEmpty()) {
                        resultRows.addView(TextView(context).apply {
                            text = if (outcome.cancelled) "Search stopped." else "No matches found."
                            textSize = 14f
                            setPadding(0, dp(8), 0, dp(8))
                        })
                    } else {
                        outcome.hits.forEach { hit ->
                            val resultName = hit.displayName ?: hit.entry.metadata.name
                            val moveOnLongPress = View.OnLongClickListener {
                                if (isSearchOpen()) {
                                    closeSearch()
                                    onMove(hit)
                                }
                                true
                            }
                            val cachedIcon = iconResolver.peekCached(hit.entry, dp(44))
                            val icon = FileIconView.createDefault(
                                context, hit.entry, hit.entry.metadata, asGrid = false, iconSizeDp = 40,
                            ).apply {
                                if (cachedIcon != null) {
                                    tag = cachedIcon
                                    if (cachedIcon.bitmap != null) setImageBitmap(cachedIcon.bitmap)
                                    else setImageDrawable(null)
                                }
                                contentDescription = resultName
                                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                                    marginEnd = dp(10)
                                }
                                if (launcherDragSurface == null) setOnLongClickListener(moveOnLongPress)
                            }
                            if (launcherDragSurface != null) {
                                val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
                                var downX = 0f
                                var downY = 0f
                                var longPressed = false
                                var dragging = false
                                val gesture = android.view.GestureDetector(
                                    context,
                                    object : android.view.GestureDetector.SimpleOnGestureListener() {
                                        override fun onDown(event: MotionEvent) = true
                                        override fun onLongPress(event: MotionEvent) { longPressed = true }
                                    },
                                )
                                icon.setOnTouchListener { view, event ->
                                    gesture.onTouchEvent(event)
                                    when (event.actionMasked) {
                                        MotionEvent.ACTION_DOWN -> {
                                            downX = event.x
                                            downY = event.y
                                            longPressed = false
                                            dragging = false
                                            true
                                        }
                                        MotionEvent.ACTION_MOVE -> {
                                            if (dragging) {
                                                sendLauncherDrag(LauncherFileDrags.MOVE, view, event, hit)
                                            } else if (longPressed &&
                                                (kotlin.math.abs(event.x - downX) > touchSlop ||
                                                    kotlin.math.abs(event.y - downY) > touchSlop)) {
                                                dragging = true
                                                sendLauncherDrag(LauncherFileDrags.BEGIN, view, event, hit, snapshotIcon(view))
                                                hideSearchForDrag()
                                            }
                                            true
                                        }
                                        MotionEvent.ACTION_UP -> {
                                            if (dragging) {
                                                sendLauncherDrag(LauncherFileDrags.DROP, view, event, hit)
                                                closeSearch()
                                            } else if (longPressed) {
                                                if (isSearchOpen()) {
                                                    closeSearch()
                                                    onMove(hit)
                                                }
                                            } else if (isSearchOpen()) {
                                                closeSearch()
                                                onOpen(hit)
                                            }
                                            true
                                        }
                                        MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                                            if (dragging) {
                                                sendLauncherDrag(LauncherFileDrags.CANCEL, view, event, hit)
                                                closeSearch()
                                            }
                                            dragging = false
                                            true
                                        }
                                        else -> true
                                    }
                                }
                            }
                            val row = LinearLayout(context).apply {
                                orientation = LinearLayout.HORIZONTAL
                                gravity = Gravity.CENTER_VERTICAL
                                setPadding(dp(8), dp(6), dp(8), dp(6))
                                isClickable = true
                                isFocusable = true
                                addView(icon)
                                val labels = LinearLayout(context).apply {
                                    orientation = LinearLayout.VERTICAL
                                    gravity = Gravity.CENTER_VERTICAL
                                    val path = if (hit.parentPath.isBlank()) "Current folder" else hit.parentPath
                                    addView(TextView(context).apply {
                                        text = resultName
                                        textSize = 15f
                                        setTextColor(theme.textPrimary)
                                        setTypeface(typeface, android.graphics.Typeface.BOLD)
                                    })
                                    addView(TextView(context).apply {
                                        text = path
                                        textSize = 12f
                                        setTextColor(theme.textSecondary)
                                    })
                                }
                                addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
                                setOnLongClickListener(moveOnLongPress)
                                setOnClickListener {
                                    closeSearch()
                                    onOpen(hit)
                                }
                            }
                            val iconSearchGeneration = token
                            com.infinifolder.ResourceArtworkCache.reads.execute {
                                if (dialogDismissed.get()) return@execute
                                val resolved = runCatching { iconResolver.resolve(hit.entry, dp(44)) }.getOrNull()
                                mainHandler.post {
                                    if (!dialogDismissed.get() && isSearchOpen() &&
                                        iconSearchGeneration == generation && resolved?.bitmap != null) {
                                        icon.setImageBitmap(resolved.bitmap)
                                    }
                                }
                            }
                            resultRows.addView(row, LinearLayout.LayoutParams(-1, -2))
                            resultRows.addView(View(context).apply { setBackgroundColor(theme.cardStroke) }, LinearLayout.LayoutParams(-1, dp(1)))
                        }
                    }
                }
            }, "InfiniFolderSearch").apply { isDaemon = true }
            worker?.start()
        }

        queryInput.setOnEditorActionListener { _, actionId, event ->
            if (event != null) {
                if (event.keyCode != KeyEvent.KEYCODE_ENTER && event.keyCode != KeyEvent.KEYCODE_NUMPAD_ENTER) {
                    return@setOnEditorActionListener false
                }
                // Consume the down event so TextView delivers the matching up event.
                if (event.action != KeyEvent.ACTION_UP || event.isCanceled) return@setOnEditorActionListener true
            } else if (actionId != EditorInfo.IME_ACTION_SEARCH && actionId != EditorInfo.IME_NULL) {
                return@setOnEditorActionListener false
            }
            if (worker?.isAlive != true) searchActionButton?.performClick()
            true
        }

        var dialogLayoutListener: ViewTreeObserver.OnGlobalLayoutListener? = null
        if (dialog != null) {
            dialog.setOnDismissListener {
                dialogDismissed.set(true)
                stopScan()
                reportSearchVisibility(false)
                dialogLayoutListener?.let { listener ->
                    dialog.window?.decorView?.viewTreeObserver?.takeIf { it.isAlive }
                        ?.removeOnGlobalLayoutListener(listener)
                    dialogLayoutListener = null
                }
                restoreDragSourceWindow()
            }
            dialog.setOnShowListener {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {
                    searchActionButton = this
                    setTextColor(theme.accent)
                    setOnClickListener { runSearch(this) }
                }
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setTextColor(theme.accent)
            }
            // Mark search active before attaching its own overlay window. Focus changes caused
            // by the search dialog must not dismiss the floating browser behind it.
            reportSearchVisibility(true)
            // Set resize behavior before the window is attached; changing it after show can
            // leave overlay and embedded callers using the original pan/unchanged mode.
            dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            dialog.show()
            dialog.window?.setBackgroundDrawable(GradientDrawable().apply {
                setColor(theme.surface)
                cornerRadius = dp(12).toFloat()
            })
            dialog.window?.let { window ->
                window.setLayout(
                    minOf(context.resources.displayMetrics.widthPixels - dp(32), dp(560)),
                    WindowManager.LayoutParams.WRAP_CONTENT,
                )
                val decor = window.decorView
                var lastPlacementAtTop: Boolean? = null
                var lastTopOffset: Int? = null
                fun updateDialogPlacement(imeVisible: Boolean, visibleHeight: Int) {
                    updateResultsLimit(visibleHeight, dp(132))
                    if (imeVisible) {
                        if (lastPlacementAtTop != true) {
                            lastPlacementAtTop = true
                            window.setGravity(Gravity.TOP or Gravity.CENTER_HORIZONTAL)
                        }
                        val dialogHeight = decor.height.takeIf { it > 0 } ?: decor.measuredHeight
                        val centeredOffset = if (dialogHeight > 0) {
                            ((visibleHeight - dialogHeight) / 2).coerceAtLeast(dp(12))
                        } else dp(12)
                        if (lastTopOffset != centeredOffset) {
                            lastTopOffset = centeredOffset
                            window.attributes = window.attributes.apply { y = centeredOffset }
                        }
                    } else {
                        if (lastPlacementAtTop != false) {
                            lastPlacementAtTop = false
                            lastTopOffset = null
                            window.setGravity(Gravity.CENTER)
                            window.attributes = window.attributes.apply { y = 0 }
                        }
                    }
                }
                val layoutListener = ViewTreeObserver.OnGlobalLayoutListener {
                    if (!dialog.isShowing) return@OnGlobalLayoutListener
                    val visibleFrame = Rect()
                    decor.getWindowVisibleDisplayFrame(visibleFrame)
                    val screenHeight = context.resources.displayMetrics.heightPixels
                    val insets = androidx.core.view.ViewCompat.getRootWindowInsets(decor)
                    val imeVisible = insets?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) == true ||
                        (screenHeight - visibleFrame.bottom > dp(100))
                    val imeBottom = if (imeVisible) insets
                        ?.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime())?.bottom ?: 0 else 0
                    val systemBars = insets?.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                    val insetHeight = if (imeBottom > 0) {
                        (screenHeight - maxOf(imeBottom, systemBars?.bottom ?: 0) - (systemBars?.top ?: 0))
                            .coerceAtLeast(0)
                    } else screenHeight
                    val frameHeight = visibleFrame.height().takeIf { it > 0 }
                        ?: decor.height.takeIf { it > 0 } ?: hostHeight
                    val visibleHeight = if (imeVisible && imeBottom > 0) minOf(frameHeight, insetHeight) else frameHeight
                    updateDialogPlacement(imeVisible, visibleHeight)
                }
                dialogLayoutListener = layoutListener
                decor.viewTreeObserver.addOnGlobalLayoutListener(layoutListener)
                androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(decor) { _, insets ->
                    val imeVisible = insets.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime())
                    val imeBottom = if (imeVisible)
                        insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime()).bottom else 0
                    val bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                    val insetHeight = if (imeBottom > 0)
                        (context.resources.displayMetrics.heightPixels - maxOf(imeBottom, bars.bottom) - bars.top).coerceAtLeast(0)
                    else context.resources.displayMetrics.heightPixels
                    val visibleFrame = Rect()
                    decor.getWindowVisibleDisplayFrame(visibleFrame)
                    val frameHeight = visibleFrame.height().takeIf { it > 0 } ?: decor.height
                    val visibleHeight = if (imeVisible && imeBottom > 0) minOf(frameHeight, insetHeight) else frameHeight
                    updateDialogPlacement(imeVisible, visibleHeight)
                    insets
                }
            }
        } else {
            val host = requireNotNull(embeddedHost)
            val overlay = FrameLayout(context).apply {
                setBackgroundColor(if (theme.isDark) 0x66000000 else 0x55000000)
                isClickable = true
                isFocusableInTouchMode = true
                setOnClickListener { closeSearch() }
            }
            val panel = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(6))
                background = GradientDrawable().apply {
                    setColor(theme.surface)
                    cornerRadius = dp(10).toFloat()
                }
                elevation = dp(10).toFloat()
                isClickable = true
            }
            panel.addView(TextView(context).apply {
                text = "Search this folder"
                textSize = 17f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(theme.textPrimary)
                setPadding(dp(8), dp(2), dp(8), dp(6))
            }, LinearLayout.LayoutParams(-1, -2))
            panel.addView(content, LinearLayout.LayoutParams(-1, -2))
            val actions = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
            }
            actions.addView(Button(context).apply {
                text = "Close"
                setTextColor(theme.buttonText)
                backgroundTintList = ColorStateList.valueOf(theme.buttonBackground)
                setOnClickListener { closeSearch() }
            }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
            val searchButton = Button(context).apply {
                text = "Search"
                setTextColor(theme.buttonText)
                backgroundTintList = ColorStateList.valueOf(theme.buttonBackground)
                setOnClickListener { runSearch(this) }
            }
            searchActionButton = searchButton
            actions.addView(searchButton, LinearLayout.LayoutParams(-2, -2))
            panel.addView(actions, LinearLayout.LayoutParams(-1, -2))
            val availableWidth = host.width.takeIf { it > 0 } ?: context.resources.displayMetrics.widthPixels
            val panelWidth = minOf(availableWidth - dp(16), dp(560)).coerceAtLeast(dp(120))
            overlay.addView(panel, FrameLayout.LayoutParams(
                panelWidth, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL,
            ).apply { topMargin = dp(8) })
            inlineOverlay = overlay
            host.addView(overlay, FrameLayout.LayoutParams(-1, -1))
            val positionPanel: () -> Unit = {
                if (overlay.parent === host) {
                    val hostLocation = IntArray(2)
                    host.getLocationOnScreen(hostLocation)
                    val visibleFrame = Rect()
                    host.getWindowVisibleDisplayFrame(visibleFrame)
                    val hostTop = hostLocation[1]
                    val screenHeight = maxOf(
                        context.resources.displayMetrics.heightPixels,
                        hostTop + host.height,
                    )
                    val windowInsets = androidx.core.view.ViewCompat.getRootWindowInsets(host)
                        ?: androidx.core.view.ViewCompat.getRootWindowInsets(overlay)
                    val imeVisible = windowInsets?.isVisible(
                        androidx.core.view.WindowInsetsCompat.Type.ime(),
                    ) == true
                    val imeBottom = if (imeVisible) windowInsets
                        ?.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime())?.bottom ?: 0 else 0
                    // SurfaceControlViewHost does not always deliver IME insets to its child
                    // views. Its visible display frame still tracks the keyboard, so prefer
                    // that screen-space edge when it has been shortened by a keyboard.
                    val frameShowsKeyboard = visibleFrame.height() > 0 &&
                        screenHeight - visibleFrame.bottom > dp(100)
                    val keyboardTop = when {
                        frameShowsKeyboard -> visibleFrame.bottom
                        imeBottom > 0 -> (screenHeight - imeBottom).coerceAtLeast(0)
                        else -> Int.MAX_VALUE
                    }
                    val visibleTopScreen = if (visibleFrame.height() > 0) visibleFrame.top else hostTop
                    val visibleBottomScreen = minOf(
                        if (visibleFrame.height() > 0) visibleFrame.bottom else hostTop + host.height,
                        keyboardTop,
                        hostTop + host.height,
                    )
                    val visibleTop = (visibleTopScreen - hostTop).coerceIn(0, host.height)
                    val visibleBottom = (visibleBottomScreen - hostTop).coerceIn(visibleTop, host.height)
                    val visibleHeight = (visibleBottom - visibleTop).coerceAtLeast(dp(80))
                    updateResultsLimit(visibleHeight, dp(104))
                    panel.post {
                        if (overlay.parent === host) {
                            val centeredTop = visibleTop + (visibleHeight - panel.height) / 2
                            // The panel's layout params already contribute an 8dp top margin.
                            panel.translationY = (centeredTop - dp(8)).coerceAtLeast(visibleTop).toFloat()
                        }
                    }
                }
            }
            val layoutListener = ViewTreeObserver.OnGlobalLayoutListener { positionPanel() }
            inlineLayoutListener = layoutListener
            host.viewTreeObserver.addOnGlobalLayoutListener(layoutListener)
            androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(overlay) { _, insets ->
                overlay.post { positionPanel() }
                insets
            }
            androidx.core.view.ViewCompat.requestApplyInsets(overlay)
            overlay.post { positionPanel() }
            reportSearchVisibility(true)
        }
        queryInput.beginEditing()
    }
}
