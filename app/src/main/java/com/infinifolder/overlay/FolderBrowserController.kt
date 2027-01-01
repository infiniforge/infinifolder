package com.infinifolder.overlay

import android.animation.LayoutTransition
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.FileObserver
import android.os.Handler
import android.os.SystemClock
import android.os.ResultReceiver
import android.os.storage.StorageManager
import io.github.gretchycat.infiniselect.DocumentAccess
import android.provider.Settings
import android.view.DragEvent
import android.view.Gravity
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.infinifolder.BrowserDefaults
import com.infinifolder.BrowserLocations
import com.infinifolder.DesktopTransferRequests
import com.infinifolder.FileEntryCard
import com.infinifolder.FileIconView
import com.infinifolder.FileViewGrid
import com.infinifolder.ResourceUsageHistory
import com.infinifolder.BrowserViewMode
import com.infinifolder.CompanionViewerDefaults
import com.infinifolder.EmbeddedActionActivity
import com.infinifolder.HomeItemActivity
import com.infinifolder.LaunchProgramsBroker
import com.infinifolder.HomeShortcutDragActivity
import com.infinifolder.HomeShortcuts
import com.infinifolder.MainActivity
import com.infinifolder.NetworkConnectionsDirectory
import com.infinifolder.PinBoardDirectory
import com.infinifolder.PullToRefreshScrollView
import com.infinifolder.ResourceIconResolver
import com.infinifolder.SafLocationsDirectory
import com.infinifolder.StorageSearchDialog
import com.infinifolder.SearchResultsDirectory
import com.infinifolder.SelectionBreadcrumb
import com.infinifolder.SelectionBreadcrumbState
import com.infinifolder.SelectionLocationFallback
import com.infinifolder.VirtualizedEntrySurface
import com.infinifolder.DiskSpaceProfile
import com.infinifolder.archive.ArchiveFormats
import com.infinifolder.archive.ArchiveUri
import com.infinifolder.apps.AppsUri
import com.infinifolder.model.ProviderResult
import com.infinifolder.model.ResourceEntry
import com.infinifolder.model.ResourceMetadata
import com.infinifolder.model.ResourceRef
import com.infinifolder.ops.FileOperations
import com.infinifolder.shortcut.ShortcutInfo
import com.infinifolder.storage.StorageRuntime
import com.infinifolder.theme.ThemeManager
import com.infinifolder.theme.ThemeColors
import com.infinifolder.viewer.MediaType
import com.infinifolder.viewer.MediaTypeDetector
import io.github.gretchycat.infiniselect.FileSelectionContract
import java.io.IOException
import java.util.function.Consumer
import kotlin.math.roundToInt

private const val WORKSPACE_EDIT_ACTION = "workspace_edit"
private const val DOCK_CONFIGURATION_ACTION = "dock_configure"
private const val LAUNCH_BACKGROUND_ALPHA = 51

private data class MediaQueueTarget(val uri: Uri, val isContainer: Boolean)

/**
 * Read-only floating browser. It shares the application's storage graph and leaves edits to
 * MainActivity.
 */
internal class FolderBrowserController(
    context: Context,
    private val embedded: Boolean = false,
    private val attachView: (View, WindowManager.LayoutParams) -> Unit,
    private val detachView: (View) -> Unit,
    private val closeRequested: () -> Unit,
    private val locationChanged: (Uri?, Boolean) -> Unit = { _, _ -> },
    private val updateAttachedWindow: ((View, WindowManager.LayoutParams) -> Unit)? = null,
    private val setWindowBackgroundBlurRadius: ((Int) -> Unit)? = null,
    private val openEmbeddedSelections: Boolean = false,
    private val viewModeOwnerPackage: String? = null,
) : ContextWrapper(context) {
    private lateinit var windows: WindowManager
    private lateinit var runtime: StorageRuntime
    private lateinit var params: WindowManager.LayoutParams
    private lateinit var root: FrameLayout
    private var blurEnabledListener: Consumer<Boolean>? = null
    private lateinit var containerIcon: android.widget.FrameLayout
    private lateinit var breadcrumbs: LinearLayout
    private lateinit var breadcrumbScroll: HorizontalScrollView
    private lateinit var grid: LinearLayout
    private lateinit var scroll: PullToRefreshScrollView
    private lateinit var strip: HorizontalScrollView
    private lateinit var stripItems: LinearLayout
    private var stripIcons: Int? = null
    private var dockSlotWidthDp: Int? = null
    private var horizontalStrip = false
    private var stripAnimateMoves = false
    private var dockHeightDp: Int? = null
    private var embeddedBackgroundColor: Int? = null
    private var shortcutDisplayNames: Map<ResourceRef, String> = emptyMap()
    private var embeddedBackgroundAlpha: Int? = null
    private var directoryPresentation: EmbeddedDirectoryLayout.Presentation? = null
    private lateinit var windowSurface: LinearLayout
    private var restoreStripX: Int? = null
    private var largeEntrySurface: VirtualizedEntrySurface? = null
    private var toolbar: View? = null
    private var viewModeToggle: View? = null
    private var breadcrumbsEnabled = true
    private var sortByModified = false
    private var selectLinkDocuments = false
    private var selectArchivesAsFiles = false
    private var mediaQueueEnabled = true
    private var embeddedWidth = 1
    private var embeddedHeight = 1
    private var current: Uri? = null
    private var currentDisplayName: String? = null
    private var currentSpaceProfileView: FrameLayout? = null
    private var spaceProfileGeneration = 0L

    private data class Crumb(val uri: Uri, val name: String)

    private val trail = mutableListOf<Crumb>()
    private var selectionStartUri: String? = null
    private var lockedSelectionRoot: Uri? = null
    private var lockedSelectionRootName = ""

    private fun selectionRootUri(): Uri =
        lockedSelectionRoot ?: com.infinifolder.storage.ContainerLinksProvider.ROOT

    private fun selectionRootName(): String =
        if (lockedSelectionRoot != null) lockedSelectionRootName else "Virtual root"

    private val selectionBreadcrumbsKey = "floating_selector_breadcrumbs_v1"
    private var breadcrumbGeneration = 0L
    private var defaultViewMode = BrowserViewMode.GRID
    private var viewMode = BrowserViewMode.GRID
    private val iconMode: Boolean get() = viewMode.showsIcons
    private var iconDp = 56
    private var currentListingComplete = true
    private val refreshArtwork = Runnable {
        if (windowView != null) {
            render(currentEntries)
        }
    }
    private var registrySubscription: AutoCloseable? = null
    private var presentationSubscription: AutoCloseable? = null
    private val iconPreferencesListener =
        android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (
                key in
                    setOf("active_icon_theme", "icon_theme_revision", "raw_media_metadata_revision")
            )
                onMain { refreshArtwork.run() }
        }
    private val iconResolverDelegate = lazy {
        ResourceIconResolver(applicationContext).apply {
            onArtworkChanged = { uri -> onMain {
                val refresh = entryIconRefreshers[uri]
                if (refresh != null) {
                    val visible = android.graphics.Rect()
                    if (refresh.first.isAttachedToWindow && refresh.first.getGlobalVisibleRect(visible))
                        refresh.second()
                } else if (uri == current) {
                    refreshContainerIcon(uri)
                }
            } }
        }
    }
    private val iconResolver by iconResolverDelegate
    private val pendingIcons = mutableListOf<Pair<View, () -> Unit>>()
    private val entryIconRefreshers = mutableMapOf<Uri, Pair<View, () -> Unit>>()
    private var visibleIconsScheduled = false
    private var renderGeneration = 0
    private var windowView: View? = null
    private var loadGeneration = 0
    private var navigationGeneration = 0
    private val launcherRefreshHandler = Handler(android.os.Looper.getMainLooper())
    private var launcherObserver: FileObserver? = null
    private var launcherObservedDirectory: Uri? = null
    private var launcherTouchActive = false
    private var searchDialogVisible = false
    private var launcherTransferActive = false
    private var suppressHostDismissUntil = 0L
    private var deferredListing: (() -> Unit)? = null
    private val refreshLauncherDirectory = Runnable { refresh() }
    private var currentEntries: List<ResourceEntry> = emptyList()
    private var listingReady = false
    private var resizeReflowScheduled = false

    private data class DragItem(
        val card: View,
        val icon: View,
        val entry: ResourceEntry,
        val name: TextView,
        val metadata: TextView?,
    )

    private data class LauncherDrag(val token: String, var observer: ResultReceiver? = null)

    private val dragItems = mutableListOf<DragItem>()
    private var dockInsertionPreviewIndex: Int? = null
    private var dockInsertionSlotWidthPx = 0
    private var dockVisibleSlots = 0
    private var dockInsertionTail: View? = null
    private var dockInsertionMarker: GradientDrawable? = null
    private var launcherDrag: LauncherDrag? = null
    private var launcherTransferFlags: Int? = null
    private var systemDialogsRegistered = false
    // Keep API 33 types out of the service's field signatures for API 26 devices.
    private var floatingBackDispatcher: Any? = null
    private var floatingBackCallback: Any? = null
    private var selectionMode = false
    private var selectionAllowMultiple = false
    private var selectionSaveMode = false
    private var selectionDirectoryMode = false
    private var selectionSaveFileName: String? = null
    private var selectionNewFileMimeType: String? = null
    private var selectionNewFileExtension: String? = null
    private var selectionRecursiveAudioDirectories = false
    private var selectionMimeTypes: List<String> = emptyList()
    private var selectionExtensions: List<String> = emptyList()
    private var callerFileActions: List<io.github.gretchycat.infiniselect.SelectionAction> =
        emptyList()
    private var hideUnsupportedSelectionFiles = false
    private var selectionRestoreScrollY: Int? = null
    private var selectionReceiver: ResultReceiver? = null
    @Volatile private var selectionScanning = false

    private data class SelectionParent(val uri: Uri, val name: String, val coverUri: Uri? = null)

    private val selectedEntries = linkedMapOf<String, ResourceEntry>()
    private var selectionDoneView: TextView? = null
    private var normalActionView: View? = null
    private val systemDialogs =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                // Recents/Home can leave an application overlay focused. Receiving
                // this system event does not request that Android close its own UI.
                if (intent.action == Intent.ACTION_CLOSE_SYSTEM_DIALOGS) dismissFromHost()
            }
        }

    fun initialize() {
        runtime = StorageRuntime.get(applicationContext)
        registrySubscription =
            com.infinifolder.preview.IconRegistry.listen(filesDir) {
                onMain { refreshArtwork.run() }
            }
        presentationSubscription = com.infinifolder.FolderConfiguration.listen { folder ->
            onMain {
                if (windowView != null && current == folder) show(folder, currentDisplayName)
            }
        }
        getSharedPreferences("browser", MODE_PRIVATE)
            .registerOnSharedPreferenceChangeListener(iconPreferencesListener)
        ThemeManager.init(applicationContext)
        val defaultIconDp = getSharedPreferences("browser", MODE_PRIVATE).getInt("icon_size_dp", 56)
        iconDp =
            getSharedPreferences("floating_window", MODE_PRIVATE)
                .getInt("icon_size_dp", defaultIconDp)
                .coerceIn(32, 120)
        viewMode = savedViewMode()
        defaultViewMode = viewMode
        windows = getSystemService(WINDOW_SERVICE) as WindowManager
        if (!embedded) {
            ContextCompat.registerReceiver(
                this,
                systemDialogs,
                IntentFilter(Intent.ACTION_CLOSE_SYSTEM_DIALOGS),
                ContextCompat.RECEIVER_EXPORTED,
            )
            systemDialogsRegistered = true
        }
    }

    private fun savedViewMode(): BrowserViewMode {
        val preferences = getSharedPreferences(viewModePreferencesName(), MODE_PRIVATE)
        return BrowserViewMode.fromPreference(
            preferences.getString("view_mode", null),
            preferences.getBoolean("icon_mode", true),
        )
    }

    private fun setViewMode(mode: BrowserViewMode) {
        defaultViewMode = mode
        viewMode = mode
        updateViewModeToggleLabel()
        getSharedPreferences(viewModePreferencesName(), MODE_PRIVATE)
            .edit()
            .putString("view_mode", mode.name)
            .putBoolean("icon_mode", mode.showsIcons)
            .apply()
    }

    private fun viewModePreferencesName(): String =
        viewModeOwnerPackage?.takeIf { it != packageName }
            ?.let { "floating_window_view_${Uri.encode(it)}" }
            ?: "floating_window"

    private fun updateViewModeToggleLabel() {
        val toggle = viewModeToggle as? TextView ?: return
        toggle.text = when (viewMode) {
            BrowserViewMode.LIST -> "▦"
            BrowserViewMode.GRID -> "▧"
            BrowserViewMode.STAGGERED -> "☷"
        }
        toggle.contentDescription = when (viewMode.next()) {
            BrowserViewMode.LIST -> "Switch to List view"
            BrowserViewMode.GRID -> "Switch to Grid view"
            BrowserViewMode.STAGGERED -> "Switch to Staggered Icons view"
        }
        toggle.tooltipText = toggle.contentDescription
    }

    fun open(intent: Intent?) {
        breadcrumbsEnabled = intent?.getBooleanExtra("breadcrumbs", true) ?: true
        sortByModified = intent?.getBooleanExtra("sortModified", false) ?: false
        selectArchivesAsFiles = intent?.getBooleanExtra("selectArchivesAsFiles", false) ?: false
        mediaQueueEnabled = intent?.getBooleanExtra("mediaQueueEnabled", true) ?: true
        selectLinkDocuments = intent?.getBooleanExtra("selectLinkDocuments", false) ?: false
        val preferredView = io.github.gretchycat.infiniselect.FileViewMode.fromWire(
            intent?.getStringExtra(FileSelectionContract.EXTRA_PREFERRED_VIEW_MODE)
        )
        viewMode = when (preferredView) {
            io.github.gretchycat.infiniselect.FileViewMode.LIST -> BrowserViewMode.LIST
            io.github.gretchycat.infiniselect.FileViewMode.ICON -> BrowserViewMode.GRID
            null -> savedViewMode()
        }
        defaultViewMode = viewMode
        updateViewModeToggleLabel()
        selectionScanning = false
        selectionMode = intent?.getBooleanExtra(EXTRA_SELECTION_MODE, false) == true
        selectionAllowMultiple = intent?.getBooleanExtra(EXTRA_ALLOW_MULTIPLE, false) == true
        selectionSaveMode = intent?.getBooleanExtra(EXTRA_SELECTION_SAVE_MODE, false) == true
        selectionDirectoryMode = intent?.getBooleanExtra(io.github.gretchycat.infiniselect.StorageAccess.EXTRA_DIRECTORY_ONLY, false) == true
        selectionSaveFileName = intent?.getStringExtra(FileSelectionContract.EXTRA_SAVE_FILE_NAME)
        selectionNewFileMimeType =
            intent?.getStringExtra(FileSelectionContract.EXTRA_NEW_FILE_MIME_TYPE)
        selectionNewFileExtension =
            intent?.getStringExtra(FileSelectionContract.EXTRA_NEW_FILE_EXTENSION)
        selectionRecursiveAudioDirectories =
            intent?.getBooleanExtra(EXTRA_ALLOW_RECURSIVE_AUDIO_DIRECTORIES, false) == true
        selectionMimeTypes = intent?.getStringArrayListExtra(EXTRA_SELECTION_MIME_TYPES).orEmpty()
        selectionExtensions = intent?.getStringArrayListExtra(EXTRA_SELECTION_EXTENSIONS).orEmpty()
        callerFileActions =
            runCatching {
                    io.github.gretchycat.infiniselect.SelectionAction.fromWire(
                        intent
                            ?.getStringArrayListExtra(FileSelectionContract.EXTRA_FILE_ACTION_IDS)
                            .orEmpty(),
                        intent
                            ?.getStringArrayListExtra(
                                FileSelectionContract.EXTRA_FILE_ACTION_LABELS
                            )
                            .orEmpty(),
                    )
                }
                .getOrDefault(emptyList())
        hideUnsupportedSelectionFiles =
            intent?.getBooleanExtra(EXTRA_HIDE_UNSUPPORTED, false) == true
        val embeddedState = if (embedded) intent?.getBundleExtra("browserState") else null
        restoreStripX = embeddedState?.takeIf { it.containsKey("scrollX") }?.getInt("scrollX")
        selectionRestoreScrollY =
            (embeddedState?.getInt("scroll") ?: intent?.getIntExtra(EXTRA_SELECTION_SCROLL_Y, 0))
                ?.coerceAtLeast(0)
        selectedEntries.clear()
        val receiver =
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                intent?.getParcelableExtra(EXTRA_SELECTION_RECEIVER, ResultReceiver::class.java)
            } else
                @Suppress("DEPRECATION")
                (intent?.getParcelableExtra(EXTRA_SELECTION_RECEIVER) as? ResultReceiver)
        if (receiver != null || !embedded) selectionReceiver = receiver
        val uri = intent?.data ?: intent?.getStringExtra(EXTRA_URI)?.let(Uri::parse)
        if (uri == null) {
            if (selectionMode)
                finishSelection(
                    FileSelectionContract.RESULT_FALLBACK,
                    Bundle().apply {
                        putBoolean(FileSelectionContract.EXTRA_FALLBACK_TO_SOURCES, true)
                        putString(
                            FileSelectionContract.EXTRA_FAILURE_MESSAGE,
                            "InfiniFolder could not open its file browser",
                        )
                    },
                )
            closeRequested()
            return
        }
        if (!embedded && !Settings.canDrawOverlays(this)) {
            if (selectionMode)
                finishSelection(
                    FileSelectionContract.RESULT_FALLBACK,
                    Bundle().apply {
                        putBoolean(FileSelectionContract.EXTRA_FALLBACK_TO_SOURCES, true)
                        putString(
                            FileSelectionContract.EXTRA_FAILURE_MESSAGE,
                            "Allow display over other apps to use InfiniFolder's floating selector",
                        )
                    },
                )
            else
                Toast.makeText(
                        this,
                        "Allow display over other apps to open this floating container",
                        Toast.LENGTH_LONG,
                    )
                    .show()
            closeRequested()
            return
        }
        lockedSelectionRoot =
            if (selectionMode && intent?.getBooleanExtra("lockRoot", false) == true) uri else null
        lockedSelectionRootName =
            intent?.getStringExtra(EXTRA_DISPLAY_NAME)?.takeIf { it.isNotBlank() }
                ?: containerName(uri)
        try {
            if (windowView == null) createWindow()
            applyToolbarVisibility()
            updateSelectionControls()
            val displayName = intent?.getStringExtra(EXTRA_DISPLAY_NAME)
            if (selectionMode) {
                selectionStartUri = uri.toString()
                val rootUri = selectionRootUri()
                val restored =
                    SelectionBreadcrumbState.decode(
                        if (embedded) embeddedState?.getString("route")
                        else
                            getSharedPreferences("browser", MODE_PRIVATE)
                                .getString(selectionBreadcrumbsKey, null),
                        uri.toString(),
                        rootUri.toString(),
                    )
                if (restored != null) {
                    trail.clear()
                    trail.addAll(restored.map { Crumb(Uri.parse(it.uri), it.name) })
                    val last = trail.last()
                    show(last.uri, last.name)
                    resolveSelectionBreadcrumbs(last.uri, last.name, breadcrumbGeneration)
                } else {
                    show(uri, displayName, resetRoot = true)
                }
            } else {
                selectionStartUri = null
                show(uri, displayName, resetRoot = true)
            }
        } catch (error: Exception) {
            com.infinifolder.storage.DiagnosticLog.record(
                "floating.selector.initialize-failed",
                error = error,
            )
            // Embedded setup is synchronous; its session owner releases the view and host.
            if (embedded) throw error
            if (selectionMode)
                finishSelection(
                    FileSelectionContract.RESULT_FALLBACK,
                    Bundle().apply {
                        putBoolean(FileSelectionContract.EXTRA_FALLBACK_TO_SOURCES, true)
                        putString(
                            FileSelectionContract.EXTRA_FAILURE_MESSAGE,
                            error.message
                                ?: "InfiniFolder could not initialize its floating selector",
                        )
                    },
                )
            else
                Toast.makeText(
                        this,
                        error.message ?: "Could not open floating window",
                        Toast.LENGTH_LONG,
                    )
                    .show()
            removeWindow()
            closeRequested()
        }
        return
    }

    private fun createWindow() {
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).roundToInt()
        val theme = ThemeManager.activeTheme
        val background = theme.background
        val foreground = theme.textPrimary
        val blurAvailable = !embedded && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            runCatching { windows.isCrossWindowBlurEnabled }.getOrDefault(false)
        val floatingBackdropTheme = if (blurAvailable) theme.copy(
            background = if (theme.isDark) 0x80000000.toInt() else 0x80FFFFFF.toInt()
        ) else theme
        root =
            object : FrameLayout(this) {
                    private var receivedFocus = false
                    private var widgetHoldHandled = false
                    private var heldItem: DragItem? = null
                    private var heldX = 0f
                    private var heldY = 0f
                    private var draggingItem = false
                    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
                    private val widgetHold = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
                        override fun onDown(event: MotionEvent) = true

                        override fun onLongPress(event: MotionEvent) {
                            if (current == null) return
                            val launcherTouch = usesLauncherTouch()
                            if (!launcherTouch && !handlesWorkspaceHold()) return
                            val item = if (launcherTouch) launcherItemAt(event.x, event.y, contentOnly = true) else null
                            if (item == null && !handlesWorkspaceHold()) return
                            widgetHoldHandled = true
                            heldItem = item
                            heldX = event.x
                            heldY = event.y
                            cancelWidgetTouch(event)
                        }
                    })

                    private fun editWorkspaceWidget() {
                        val source = current ?: return
                        finishSelection(
                                FileSelectionContract.RESULT_SELECTED,
                                Bundle().apply {
                                    putString(FileSelectionContract.EXTRA_RESULT_URI, source.toString())
                                    putString(FileSelectionContract.EXTRA_RESULT_NAME, currentDisplayName)
                                    putString(FileSelectionContract.EXTRA_RESULT_FILE_ACTION, WORKSPACE_EDIT_ACTION)
                                },
                            )
                    }

                    private fun sendDrag(action: Int, event: MotionEvent, token: String? = null, icon: Bitmap? = null) {
                        when (action) {
                            LauncherFileDrags.BEGIN -> launcherTransferActive = true
                            LauncherFileDrags.DROP, LauncherFileDrags.CANCEL -> launcherTransferActive = false
                        }
                        val isLink = heldItem?.let { com.infinifolder.storage.LinkResolver.kind(it.entry.metadata) != null } ?: false
                        LauncherFileDrags.send(action, launcherSurface(), if (embedded) event.x else event.rawX,
                            if (embedded) event.y else event.rawY, token, icon, isLink)
                    }

                    private fun handleHeldTouch(event: MotionEvent) {
                        val item = heldItem
                        when (event.actionMasked) {
                            MotionEvent.ACTION_MOVE -> if (item != null) {
                                val transfer = LauncherFileDrags.attached && usesLauncherTouch()
                                if (draggingItem) {
                                    if (transfer) sendDrag(LauncherFileDrags.MOVE, event)
                                } else if (kotlin.math.abs(event.x - heldX) > touchSlop || kotlin.math.abs(event.y - heldY) > touchSlop) {
                                    draggingItem = true
                                    if (transfer) sendDrag(LauncherFileDrags.BEGIN, event, icon = launcherDragIcon(item))
                                }
                            }
                            MotionEvent.ACTION_UP -> {
                                if (draggingItem && item != null) {
                                    if (LauncherFileDrags.attached && usesLauncherTouch()) {
                                        val token = DesktopTransferRequests.registerDrag(item.entry.uri)
                                        sendDrag(LauncherFileDrags.DROP, event, token)
                                    } else if (launcherTransferActive) sendDrag(LauncherFileDrags.CANCEL, event)
                                } else if (item != null) {
                                    when {
                                        embedded && openEmbeddedSelections &&
                                            callerFileActions.singleOrNull()?.id == DOCK_CONFIGURATION_ACTION ->
                                            selectEntry(item.entry, DOCK_CONFIGURATION_ACTION)
                                        embedded && openEmbeddedSelections && callerFileActions.isNotEmpty() &&
                                            !handlesWorkspaceHold() -> showLauncherEntryActions(item.entry, item.card)
                                        else -> showLauncherEntryActions(item.entry, item.card)
                                    }
                                } else if (handlesWorkspaceHold()) editWorkspaceWidget()
                                else if (embedded && openEmbeddedSelections) current?.let { launchInMain(it, inApp = true) }
                                draggingItem = false
                                heldItem = null
                            }
                            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                                if (draggingItem) sendDrag(LauncherFileDrags.CANCEL, event)
                                draggingItem = false
                                heldItem = null
                            }
                        }
                    }

                    private fun cancelWidgetTouch(event: MotionEvent) {
                        val cancel = MotionEvent.obtain(event)
                        try {
                            cancel.action = MotionEvent.ACTION_CANCEL
                            super.dispatchTouchEvent(cancel)
                        } finally {
                            cancel.recycle()
                        }
                    }

                    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
                        super.onWindowFocusChanged(hasWindowFocus)
                        if (hasWindowFocus) receivedFocus = true
                        else if (receivedFocus && !embedded) dismissFromHost()
                    }

                    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
                        super.onSizeChanged(w, h, oldw, oldh)
                        if (w != oldw && horizontalStrip && stripIcons == null && listingReady) {
                            post { if (horizontalStrip && listingReady) render(currentEntries) }
                        }
                    }

                    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
                        if (
                            event.keyCode in
                                setOf(
                                    android.view.KeyEvent.KEYCODE_BACK,
                                    android.view.KeyEvent.KEYCODE_ESCAPE,
                                )
                        ) {
                            if (
                                event.action == android.view.KeyEvent.ACTION_UP && !event.isCanceled
                            ) {
                                if (!embedded || !goBack()) {
                                    if (!embedded) dismissWindow()
                                }
                            }
                            return true
                        }
                        return super.dispatchKeyEvent(event)
                    }

                    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                        val action = event.actionMasked
                        if (action == MotionEvent.ACTION_OUTSIDE) {
                            dismissFromHost()
                            return true
                        }
                        if (!searchDialogVisible && usesLauncherTouch() && action == MotionEvent.ACTION_DOWN) {
                            launcherTouchActive = true
                        }
                        return try {
                            if (searchDialogVisible) {
                                super.dispatchTouchEvent(event)
                            } else if (usesLauncherTouch() || handlesWorkspaceHold()) {
                                if (action == MotionEvent.ACTION_DOWN) {
                                    widgetHoldHandled = false
                                    heldItem = null
                                    draggingItem = false
                                }
                                widgetHold.onTouchEvent(event)
                                if (widgetHoldHandled) {
                                    handleHeldTouch(event)
                                    true
                                } else super.dispatchTouchEvent(event) || handlesWorkspaceHold()
                            } else super.dispatchTouchEvent(event)
                        } finally {
                            if (launcherTouchActive && (action == MotionEvent.ACTION_UP ||
                                    action == MotionEvent.ACTION_CANCEL)
                            ) {
                                launcherTouchActive = false
                                if (deferredListing != null) {
                                    // Let a card's posted click run before replacing it.
                                    launcherRefreshHandler.post {
                                        if (!launcherTouchActive) {
                                            val ready = deferredListing
                                            deferredListing = null
                                            ready?.invoke()
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                .apply {
                    if (embedded) {
                        // A root elevation creates window surface insets, shifting embedded
                        // content.
                        setBackgroundColor(background)
                        setPadding(0, 0, 0, 0)
                        elevation = 0f
                    } else {
                        this.background =
                            ThemeManager.createFloatingFrameDrawable(floatingBackdropTheme, density)
                        setPadding(dp(3), dp(3), dp(3), dp(3))
                        elevation = dp(12).toFloat()
                    }
                    setOnDragListener { _, event ->
                        if (launcherDrag == null) false
                        else
                            when (event.action) {
                                DragEvent.ACTION_DRAG_STARTED ->
                                    event.clipDescription?.let {
                                        it.hasMimeType(HomeShortcutDragActivity.MIME_TYPE) ||
                                            it.hasMimeType(DesktopTransferRequests.DRAG_MIME)
                                    } == true
                                DragEvent.ACTION_DRAG_ENDED -> {
                                    clearLauncherDrag(cancel = false)
                                    launcherTransferActive = false
                                    true
                                }
                                else -> false
                            }
                    }
                }
        val bar =
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                this.background = ThemeManager.createToolbarDrawable(theme, density)
                setPadding(dp(8), dp(4), dp(4), dp(4))
            }
        toolbar = bar
        containerIcon =
            android.widget.FrameLayout(this).apply {
                layoutParams =
                    LinearLayout.LayoutParams(dp(TOOLBAR_HEIGHT_DP - 8), -1).apply {
                        marginEnd = dp(6)
                    }
                contentDescription = "Window location icon"
            }
        breadcrumbs =
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
        breadcrumbScroll =
            HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                isFillViewport = true
                layoutParams = LinearLayout.LayoutParams(0, -1, 1f)
                addView(breadcrumbs, ViewGroup.LayoutParams(-2, -1))
            }
        // Keep breadcrumb taps and scrolling intact. Blank title space and the current
        // breadcrumb's right half remain available as window move surfaces.
        val titleDrag = windowDragTouchListener()
        bar.setOnTouchListener(titleDrag)
        containerIcon.setOnTouchListener(windowDragTouchListener())
        breadcrumbScroll.setOnTouchListener(
            windowDragTouchListener(
                acceptDown = { _, event ->
                    val contentX = (event.x + breadcrumbScroll.scrollX).toInt()
                    val contentY = event.y.toInt()
                    (0 until breadcrumbs.childCount).none { index ->
                        val child = breadcrumbs.getChildAt(index)
                        child.isClickable &&
                            contentX >= child.left &&
                            contentX < child.right &&
                            contentY >= child.top &&
                            contentY < child.bottom
                    }
                }
            )
        )
        val openFull = openInAppButton { current?.let { launchInMain(it, inApp = true) } }
        normalActionView = openFull
        selectionDoneView =
            TextView(this).apply {
                gravity = Gravity.CENTER
                textSize = 13f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(theme.toolbarText)
                setPadding(dp(8), 0, dp(8), 0)
                minWidth = dp(54)
                visibility = View.GONE
                contentDescription = "Finish selecting files"
                tooltipText = "Finish selecting files"
                setOnClickListener {
                    if (selectionSaveMode) completeSaveSelection() else completeMultipleSelection()
                }
            }
        val viewToggle =
            TextView(this).apply {
                gravity = Gravity.CENTER
                textSize = 21f
                setTextColor(theme.toolbarText)
                minWidth = dp(48)
                minimumHeight = dp(48)
                setOnClickListener {
                    val oldScroll = scroll.scrollY
                    setViewMode(viewMode.next())
                    render(currentEntries)
                    scroll.post { scroll.scrollTo(0, oldScroll) }
                }
            }
        viewModeToggle = viewToggle
        val searchAction = TextView(this).apply {
            text = "🔍"
            gravity = Gravity.CENTER
            textSize = 22f
            setTextColor(theme.toolbarText)
            minWidth = dp(48)
            minimumHeight = dp(48)
            contentDescription = "Search this folder"
            tooltipText = contentDescription
            setOnClickListener { showCurrentFolderSearch() }
        }
        updateViewModeToggleLabel()
        installTitleBarFallbackDrag(viewToggle)
        installTitleBarFallbackDrag(searchAction)
        installTitleBarFallbackDrag(openFull)
        selectionDoneView?.let(::installTitleBarFallbackDrag)
        bar.addView(containerIcon)
        bar.addView(breadcrumbScroll)
        bar.addView(viewToggle)
        bar.addView(searchAction)
        bar.addView(openFull)
        bar.addView(selectionDoneView)
        grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var pressedSelectionItem: DragItem? = null
        scroll =
            PullToRefreshScrollView(this).apply {
                isFillViewport = true
                updateHeaderTheme(theme.isDark)
                viewTreeObserver.addOnScrollChangedListener {
                    largeEntrySurface?.updateViewport(scrollY, height)
                    loadVisibleIcons()
                }
                viewTreeObserver.addOnGlobalLayoutListener { loadVisibleIcons() }
                onGridTouchDown = { event ->
                    pressedSelectionItem = if (usesLauncherTouch()) null else
                        com.infinifolder.BrowserViewCoordinates.pointIn(root, this, event.x, event.y)?.let {
                            launcherItemAt(it.x, it.y, contentOnly = true)
                        }
                }
                onGridLongPressAt = {
                    if (usesLauncherTouch()) false
                    else {
                        val item = pressedSelectionItem?.takeIf { pressed ->
                            dragItems.any { it === pressed } && pressed.card.isAttachedToWindow && pressed.card.isShown
                        }
                        if (item != null) {
                            if (selectionMode) handleSelectionLongPress(item.entry, item.card)
                            else { showLauncherEntryActions(item.entry, item.card); true }
                        } else if (!selectionMode && !embedded) true else selectionMode
                    }
                }
                onRefreshListener = { current?.let { show(it, currentDisplayName) } }
                addView(grid, android.widget.FrameLayout.LayoutParams(-1, -1))
                setOnScaleGestureListener(
                    object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                        private var initialSize = 56
                        private var accumulatedScale = 1f

                        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                            initialSize = iconDp
                            accumulatedScale = 1f
                            return true
                        }

                        override fun onScale(detector: ScaleGestureDetector): Boolean {
                            accumulatedScale *= detector.scaleFactor
                            val size =
                                (initialSize * accumulatedScale).roundToInt().coerceIn(32, 120)
                            if (kotlin.math.abs(size - iconDp) >= 3) {
                                val position = scrollY
                                iconDp = size
                                getSharedPreferences("floating_window", MODE_PRIVATE)
                                    .edit()
                                    .putInt("icon_size_dp", iconDp)
                                    .apply()
                                render(currentEntries)
                                post { scrollTo(0, position) }
                            }
                            return true
                        }
                    }
                )
            }
        stripItems = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            gravity = Gravity.CENTER_VERTICAL
        }
        strip = HorizontalScrollView(this).apply {
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            visibility = View.GONE
            addView(stripItems, FrameLayout.LayoutParams(-2, -1))
            setOnScrollChangeListener { _, _, _, _, _ -> loadVisibleIcons() }
        }
        windowSurface =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(bar, LinearLayout.LayoutParams(-1, dp(TOOLBAR_HEIGHT_DP)))
                addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
                addView(strip, LinearLayout.LayoutParams(-1, 0, 1f))
            }
        root.addView(windowSurface, FrameLayout.LayoutParams(-1, -1))
        applyToolbarVisibility()
        if (!embedded) {
            addResizeHandle(left = true)
            addResizeHandle(left = false)
        }
        params =
            WindowManager.LayoutParams(
                    (resources.displayMetrics.widthPixels * 2 / 3),
                    (resources.displayMetrics.heightPixels / 2),
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                    PixelFormat.TRANSLUCENT,
                )
                .apply {
                    gravity = Gravity.TOP or Gravity.LEFT
                    x = (resources.displayMetrics.widthPixels - width - dp(12)).coerceAtLeast(0)
                    y = dp(64)
                }
        if (embedded) {
            params.width = embeddedWidth
            params.height = embeddedHeight
            params.x = 0
            params.y = 0
            params.type = WindowManager.LayoutParams.TYPE_APPLICATION
            params.flags = 0
        } else restoreWindowPlacement()
        windowView = root
        root.isFocusable = true
        root.isFocusableInTouchMode = true
        attachView(root, params)
        if (usesLauncherTouch()) LauncherFileDrags.add(this)
        root.requestFocus()
        if (!embedded) {
            registerFloatingBackCallback(root)
            registerCrossWindowBlurListener(theme, density)
        }
    }

    @android.annotation.TargetApi(Build.VERSION_CODES.S)
    private fun registerCrossWindowBlurListener(theme: ThemeColors, density: Float) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val listener = Consumer<Boolean> { enabled -> applyFloatingBlur(theme, density, enabled) }
        blurEnabledListener = listener
        runCatching { windows.addCrossWindowBlurEnabledListener(listener) }
            .onFailure {
                blurEnabledListener = null
                applyFloatingBlur(theme, density, false)
            }
    }

    @android.annotation.TargetApi(Build.VERSION_CODES.S)
    private fun applyFloatingBlur(theme: ThemeColors, density: Float, enabled: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || windowView == null) return
        val useBlur = enabled && !embedded
        val backdropTheme =
            if (useBlur) {
                theme.copy(
                    background = if (theme.isDark) 0x80000000.toInt() else 0x80FFFFFF.toInt()
                )
            } else theme
        root.background = ThemeManager.createFloatingFrameDrawable(backdropTheme, density)
        setWindowBackgroundBlurRadius?.invoke(
            if (useBlur) (FLOATING_BLUR_RADIUS_DP * density).roundToInt() else 0
        )
        root.invalidate()
        runCatching { updateWindowLayout() }
    }

    private fun updateWindowLayout() {
        val updater = updateAttachedWindow
        if (updater == null) windows.updateViewLayout(root, params) else updater(root, params)
    }

    @android.annotation.TargetApi(Build.VERSION_CODES.S)
    private fun unregisterCrossWindowBlurListener() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            blurEnabledListener?.let { listener ->
                runCatching { windows.removeCrossWindowBlurEnabledListener(listener) }
            }
        }
        blurEnabledListener = null
    }

    /** Gesture Back uses the window dispatcher on Android 13+ instead of KEYCODE_BACK. */
    private fun registerFloatingBackCallback(view: View) {
        if (android.os.Build.VERSION.SDK_INT < 33) return
        view.post {
            if (windowView !== view) return@post
            val dispatcher = view.findOnBackInvokedDispatcher() ?: return@post
            val callback = android.window.OnBackInvokedCallback { dismissWindow() }
            runCatching {
                    dispatcher.registerOnBackInvokedCallback(
                        android.window.OnBackInvokedDispatcher.PRIORITY_OVERLAY,
                        callback,
                    )
                }
                .onSuccess {
                    floatingBackDispatcher = dispatcher
                    floatingBackCallback = callback
                }
        }
    }

    private fun unregisterFloatingBackCallback() {
        val dispatcher = floatingBackDispatcher as? android.window.OnBackInvokedDispatcher
        val callback = floatingBackCallback as? android.window.OnBackInvokedCallback
        floatingBackDispatcher = null
        floatingBackCallback = null
        if (android.os.Build.VERSION.SDK_INT >= 33 && dispatcher != null && callback != null) {
            runCatching { dispatcher.unregisterOnBackInvokedCallback(callback) }
        }
    }

    private fun addResizeHandle(left: Boolean) {
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).roundToInt()
        val handle = FloatingResizeHandle(this, left).apply { elevation = dp(2).toFloat() }
        var resizing = false
        var pointerX = 0f
        var pointerY = 0f
        var windowX = 0
        var windowY = 0
        var windowWidth = 0
        var windowHeight = 0
        var minimumWidth = 0
        var minimumHeight = 0
        handle.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    resizing = true
                    val position = IntArray(2)
                    root.getLocationOnScreen(position)
                    windowX = position[0]
                    windowY = position[1]
                    windowWidth = root.width
                    windowHeight = root.height
                    pointerX = event.rawX
                    pointerY = event.rawY
                    // Preserve icon scale and enough room for the toolbar and a row.
                    // An already smaller saved window does not jump to a larger size.
                    minimumWidth = minOf(windowWidth, dp(maxOf(160, iconDp + 40)))
                    minimumHeight =
                        minOf(windowHeight, dp(maxOf(120, TOOLBAR_HEIGHT_DP + iconDp + 48)))
                    view.parent.requestDisallowInterceptTouchEvent(true)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (resizing) {
                        val bounds = displayBounds()
                        val dx = (event.rawX - pointerX).roundToInt()
                        val dy = (event.rawY - pointerY).roundToInt()
                        val oldColumns =
                            FileViewGrid.columns((params.width / density).roundToInt(), iconDp, viewMode == BrowserViewMode.STAGGERED)
                        val top = windowY.coerceIn(0, (bounds.height() - 1).coerceAtLeast(0))
                        val right =
                            (windowX + windowWidth).coerceIn(1, bounds.width().coerceAtLeast(1))
                        if (left) {
                            val minWidth = minimumWidth.coerceIn(1, right)
                            params.x = (windowX + dx).coerceIn(0, right - minWidth)
                            params.width = right - params.x
                        } else {
                            params.x = windowX.coerceIn(0, (bounds.width() - 1).coerceAtLeast(0))
                            val available = (bounds.width() - params.x).coerceAtLeast(1)
                            params.width =
                                (windowWidth + dx).coerceIn(
                                    minimumWidth.coerceIn(1, available),
                                    available,
                                )
                        }
                        params.y = top
                        val availableHeight = (bounds.height() - top).coerceAtLeast(1)
                        params.height =
                            (windowHeight + dy).coerceIn(
                                minimumHeight.coerceIn(1, availableHeight),
                                availableHeight,
                            )
                        runCatching { updateWindowLayout() }
                        // Rebase at limits so reversing direction responds immediately.
                        windowX = params.x
                        windowY = params.y
                        windowWidth = params.width
                        windowHeight = params.height
                        pointerX = event.rawX
                        pointerY = event.rawY
                        val newColumns =
                            FileViewGrid.columns((params.width / density).roundToInt(), iconDp, viewMode == BrowserViewMode.STAGGERED)
                        if (newColumns != oldColumns) reflowAfterResize()
                    }
                    true
                }
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL,
                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (resizing) {
                        resizing = false
                        view.parent.requestDisallowInterceptTouchEvent(false)
                        reflowAfterResize()
                        // Persist rendered geometry after WindowManager applies the final frame.
                        root.post { saveWindowPlacement() }
                        if (event.actionMasked == MotionEvent.ACTION_UP) view.performClick()
                    }
                    true
                }
                else -> true
            }
        }
        // A 48dp grab triangle surrounds the visible 32dp handle.
        root.addView(
            handle,
            FrameLayout.LayoutParams(
                dp(48),
                dp(48),
                Gravity.BOTTOM or if (left) Gravity.LEFT else Gravity.RIGHT,
            ),
        )
    }

    private fun reflowAfterResize() {
        if (resizeReflowScheduled) return
        resizeReflowScheduled = true
        root.postOnAnimation {
            resizeReflowScheduled = false
            if (windowView == null || !::scroll.isInitialized || !listingReady)
                return@postOnAnimation
            val position = scroll.scrollY
            render(currentEntries)
            scroll.post { scroll.scrollTo(0, position) }
        }
    }

    private fun displayBounds(): android.graphics.Rect =
        if (android.os.Build.VERSION.SDK_INT >= 30) windows.currentWindowMetrics.bounds
        else
            android.graphics.Rect(
                0,
                0,
                resources.displayMetrics.widthPixels,
                resources.displayMetrics.heightPixels,
            )

    private fun restoreWindowPlacement() {
        val saved = getSharedPreferences("floating_window", MODE_PRIVATE)
        val bounds = displayBounds()
        val density = resources.displayMetrics.density
        // Store density-independent coordinates; constrain saved geometry after rotation/display
        // changes.
        params.width =
            (saved.getFloat("width_dp", params.width / density) * density)
                .roundToInt()
                .coerceIn(1, bounds.width().coerceAtLeast(1))
        params.height =
            (saved.getFloat("height_dp", params.height / density) * density)
                .roundToInt()
                .coerceIn(1, bounds.height().coerceAtLeast(1))
        params.x =
            (saved.getFloat("x_dp", params.x / density) * density)
                .roundToInt()
                .coerceIn(0, (bounds.width() - params.width).coerceAtLeast(0))
        params.y =
            (saved.getFloat("y_dp", params.y / density) * density)
                .roundToInt()
                .coerceIn(0, (bounds.height() - params.height).coerceAtLeast(0))
    }

    private fun saveWindowPlacement() {
        if (!::params.isInitialized || !::root.isInitialized || windowView == null) return
        val density = resources.displayMetrics.density
        val location = IntArray(2)
        root.getLocationOnScreen(location)
        getSharedPreferences("floating_window", MODE_PRIVATE)
            .edit()
            .putInt("icon_size_dp", iconDp)
            .putFloat("x_dp", location[0] / density)
            .putFloat("y_dp", location[1] / density)
            .putFloat(
                "width_dp",
                root.width.takeIf { it > 0 }?.div(density) ?: params.width / density,
            )
            .putFloat(
                "height_dp",
                root.height.takeIf { it > 0 }?.div(density) ?: params.height / density,
            )
            .apply()
    }

    private fun openInAppButton(action: () -> Unit) =
        ImageButton(this).apply {
            val density = resources.displayMetrics.density
            fun dp(value: Int) = (value * density).roundToInt()
            setImageResource(com.infinifolder.R.drawable.ic_open_in_app)
            val theme = ThemeManager.activeTheme
            val fill = if (theme.isDark) 0xFFE0E8DD.toInt() else 0xFF243323.toInt()
            imageTintList =
                android.content.res.ColorStateList.valueOf(
                    if (theme.isDark) 0xFF142012.toInt() else android.graphics.Color.WHITE
                )
            backgroundTintList = null
            background =
                android.graphics.drawable.GradientDrawable().apply {
                    setColor(fill)
                    cornerRadius = dp(7).toFloat()
                    setStroke(
                        dp(2),
                        if (theme.isDark) android.graphics.Color.WHITE else 0xFF101C0F.toInt(),
                    )
                }
            layoutParams =
                LinearLayout.LayoutParams(dp(TOOLBAR_HEIGHT_DP - 8), dp(TOOLBAR_HEIGHT_DP - 8))
                    .apply { marginStart = dp(6) }
            contentDescription = "Open current directory in file manager"
            tooltipText = "Open in file manager"
            minimumWidth = dp(TOOLBAR_HEIGHT_DP - 8)
            minimumHeight = dp(TOOLBAR_HEIGHT_DP - 8)
            setPadding(dp(5), dp(5), dp(5), dp(5))
            setOnClickListener { action() }
        }

    private fun isSafAccessDenied(uri: Uri, error: Throwable): Boolean {
        if (!uri.scheme.equals("content", true) || ArchiveUri.isArchiveUri(uri) ||
            !(DocumentAccess.isTreeUri(uri) || uri.pathSegments.any { it == "document" || it == "tree" })) return false
        return generateSequence(error) { it.cause }.take(12).any { cause ->
            if (cause is SecurityException) return@any true
            val message = cause.message?.lowercase(java.util.Locale.ROOT).orEmpty()
            message.contains("permission denial") || message.contains("permission denied") ||
                message.contains("access denied") || message.contains("requires that you obtain access") ||
                message.contains("not granted")
        }
    }

    private fun show(uri: Uri, displayName: String? = null, resetRoot: Boolean = false) {
        val navigationRoot = selectionRootUri()
        if (selectionMode && !resetRoot && trail.firstOrNull()?.uri != navigationRoot) {
            com.infinifolder.storage.DiagnosticLog.record(
                "floating.selector.breadcrumb-root-missing"
            )
            show(navigationRoot, selectionRootName(), resetRoot = true)
            return
        }
        if (current == uri && horizontalStrip && restoreStripX == null) {
            restoreStripX = strip.scrollX
        } else if (current != null && current != uri) {
            restoreStripX = null
            stripIcons = null
            dockSlotWidthDp = null
            horizontalStrip = false
            stripAnimateMoves = false
            dockHeightDp = null
            embeddedBackgroundColor = null
            embeddedBackgroundAlpha = null
            directoryPresentation = null
            applyToolbarVisibility()
        }
        val sameDirectory = current == uri && !resetRoot
        val keepListing = sameDirectory && listingReady
        val previousTrail = trail.toList()
        val previousDisplayName = currentDisplayName
        if (!sameDirectory) navigationGeneration++
        current = uri
        observeLauncherDirectory(uri)
        val headerName = displayName?.takeIf { it.isNotBlank() } ?: containerName(uri)
        currentDisplayName = headerName
        val breadcrumbToken = ++breadcrumbGeneration
        if (resetRoot) {
            trail.clear()
            if (selectionMode) {
                trail.add(Crumb(navigationRoot, selectionRootName()))
                if (uri != navigationRoot) trail.add(Crumb(uri, headerName))
                resolveSelectionBreadcrumbs(uri, headerName, breadcrumbToken)
            } else {
                trail.add(Crumb(uri, headerName))
            }
        } else {
            val previous = trail.indexOfLast { it.uri == uri }
            if (previous >= 0) {
                while (trail.size > previous + 1) trail.removeAt(trail.lastIndex)
                trail[previous] = Crumb(uri, headerName)
            } else trail.add(Crumb(uri, headerName))
        }
        persistSelectionBreadcrumbs()
        if (previousTrail != trail || previousDisplayName != headerName) renderBreadcrumbs()
        if (!keepListing) {
            renderGeneration++
            pendingIcons.clear()
            entryIconRefreshers.clear()
            currentEntries = emptyList()
            shortcutDisplayNames = emptyMap()
            listingReady = false
        }
        val generation = ++loadGeneration
        val headerSize = ((TOOLBAR_HEIGHT_DP - 12) * resources.displayMetrics.density).roundToInt()
        val headerEntry =
            runtime.provider.refForUri(uri)?.let { ref ->
                ResourceEntry(
                    ref,
                    com.infinifolder.model.ResourceMetadata(headerName, "", null, null, true),
                    uri,
                )
            }
        val searchSnapshot = SearchResultsDirectory.snapshot(uri)
        val providerId = headerEntry?.ref?.providerId
        if (!keepListing) {
            showContainerIcon(null)
            grid.removeAllViews()
            grid.addView(TextView(this).apply {
                text = "Loading…"
                setTextColor(Color.GRAY)
                textSize = 14f
            })
        }
        Thread {
                var phase = "resolve provider"
                try {
                    val ref = runtime.provider.refForUri(uri)
                    phase = "validate provider"
                    val syntheticApplicationPublic = uri == BrowserLocations.uri("application_public")
                    val syntheticSafLocations = BrowserLocations.find(uri)?.key == "saf_locations"
                    val syntheticNetwork = BrowserLocations.find(uri)?.key == "network"
                    if (ref == null && !syntheticApplicationPublic && !syntheticSafLocations && !syntheticNetwork && searchSnapshot == null)
                        throw IOException("No storage provider owns this location")
                    phase = "read cached folder artwork"
                    if (!keepListing) headerEntry?.let { entry ->
                        iconResolver.cached(entry, headerSize)?.let { saved ->
                            onMain { if (generation == loadGeneration) showContainerIcon(saved) }
                        }
                    }
                    phase = "list location"
                    val listing =
                        when {
                            uri == com.infinifolder.storage.ContainerLinksProvider.ROOT ->
                                ProviderResult.Success(selectionRootEntries())
                            syntheticApplicationPublic ->
                                ProviderResult.Success(selectionApplicationPublicEntries())
                            syntheticSafLocations ->
                                ProviderResult.Success(SafLocationsDirectory.entries(this, runtime))
                            syntheticNetwork ->
                                ProviderResult.Success(NetworkConnectionsDirectory.entries(runtime))
                            searchSnapshot != null ->
                                ProviderResult.Success(searchSnapshot.outcome.hits.map { hit ->
                                    runtime.provider.refForUri(hit.entry.uri)?.let { hit.entry.copy(ref = it) } ?: hit.entry
                                })
                            else -> runtime.provider.list(requireNotNull(ref))
                        }
                    phase = "handle listing result"
                    when (val result = listing) {
                        is ProviderResult.Success -> {
                            val presentation = EmbeddedDirectoryLayout.read(
                                result.value,
                                runtime.provider::openRead,
                            )
                            com.infinifolder.DirectoryIconPresentation.observe(result.value, presentation?.directoryIcons)
                            val shortcutLabels = readShortcutDisplayNames(result.value)
                            onMain {
                                applyListingWhenIdle {
                                    if (generation == loadGeneration) {
                                        horizontalStrip = presentation?.horizontal == true
                                        stripIcons = presentation?.visibleIcons
                                        dockSlotWidthDp = presentation?.slotWidthDp
                                        stripAnimateMoves = presentation?.animateMoves == true
                                        dockHeightDp = presentation?.dockHeightDp
                                        embeddedBackgroundColor = presentation?.backgroundColor
                                        embeddedBackgroundAlpha = presentation?.backgroundAlpha
                                        val effectiveViewMode = presentation?.viewMode ?: defaultViewMode
                                        val presentationChanged = directoryPresentation != presentation || viewMode != effectiveViewMode
                                        viewMode = effectiveViewMode
                                        updateViewModeToggleLabel()
                                        val sameListing = keepListing && currentEntries == result.value &&
                                            !presentationChanged && shortcutDisplayNames == shortcutLabels
                                        directoryPresentation = presentation
                                        shortcutDisplayNames = shortcutLabels
                                        if (!keepListing || presentationChanged) applyToolbarVisibility()
                                        listingReady = true
                                        currentListingComplete = !result.isLoading
                                        if (!sameListing) {
                                            render(result.value, freshListing = true)
                                            restoreSelectionScrollPosition()
                                        } else {
                                            currentEntries = result.value
                                            scroll.isRefreshing = false
                                        }
                                    }
                                }
                            }
                            com.infinifolder.ResourceIconSidecars.observe(
                                result.value,
                                uri,
                                complete = !result.isLoading,
                            )
                            // Resolve artwork off the UI thread; listing feedback remains
                            // immediate.
                            val entry =
                                ref?.let {
                                    (runtime.provider.stat(it) as? ProviderResult.Success)
                                        ?.value
                                }
                            val artwork =
                                entry?.let {
                                    runCatching {
                                            iconResolver.resolve(
                                                it,
                                                ((TOOLBAR_HEIGHT_DP - 12) *
                                                        resources.displayMetrics.density)
                                                    .roundToInt(),
                                            )
                                        }
                                        .getOrNull()
                                }
                            onMain {
                                if (generation == loadGeneration && (!keepListing || artwork != null))
                                    showContainerIcon(artwork)
                            }
                        }
                        is ProviderResult.Failure -> throw IOException(result.message, result.cause)
                        is ProviderResult.Unsupported ->
                            throw IOException("This location cannot be browsed")
                    }
                } catch (error: Exception) {
                    com.infinifolder.storage.DiagnosticLog.record(
                        "floating.browser.location-load-failed",
                        "location=$uri provider=${providerId ?: "unresolved"} phase=$phase",
                        error,
                    )
                    onMain {
                        if (generation == loadGeneration) {
                            if (keepListing) {
                                scroll.isRefreshing = false
                                return@onMain
                            }
                            if (embedded && !openEmbeddedSelections &&
                                isSafAccessDenied(uri, error)) {
                                com.infinifolder.storage.DiagnosticLog.record(
                                    "floating.browser.saf-regrant-handoff", "location=$uri", error)
                                launchInMain(uri, inApp = true)
                                return@onMain
                            }
                            val navigationRoot = selectionRootUri()
                            if (
                                SelectionLocationFallback.shouldReturnToRoot(
                                    selectionMode = selectionMode,
                                    location = uri.toString(),
                                    root = navigationRoot.toString(),
                                )
                            ) {
                                com.infinifolder.storage.DiagnosticLog.record(
                                    "floating.selector.location.reset-to-navigation-root",
                                    "failedLocation=$uri",
                                )
                                show(navigationRoot, selectionRootName(), resetRoot = true)
                                return@onMain
                            }
                            stripIcons = null
                            dockSlotWidthDp = null
                            horizontalStrip = false
                            stripAnimateMoves = false
                            dockHeightDp = null
                            embeddedBackgroundColor = null
                            embeddedBackgroundAlpha = null
                            directoryPresentation = null
                            applyToolbarVisibility()
                            scroll.isRefreshing = false
                            grid.removeAllViews()
                            grid.addView(
                                TextView(this).apply {
                                    text = error.message ?: "Could not open container"
                                    setTextColor(Color.RED)
                                    setPadding(20, 20, 20, 20)
                                }
                            )
                        }
                    }
                }
            }
            .start()
    }

    /** Add the physical/provider ancestors behind a remembered starting folder. */
    private fun resolveSelectionBreadcrumbs(uri: Uri, displayName: String, token: Long) {
        // Locked roots use the existing visit trail, without adding physical ancestors.
        if (lockedSelectionRoot != null) return
        Thread(
                {
                    val route =
                        runCatching { buildSelectionBreadcrumbs(uri, displayName) }
                            .getOrDefault(
                                listOf(
                                    Crumb(
                                        com.infinifolder.storage.ContainerLinksProvider.ROOT,
                                        "Virtual root",
                                    ),
                                    Crumb(uri, displayName),
                                )
                            )
                    onMain {
                        if (
                            token != breadcrumbGeneration ||
                                lockedSelectionRoot != null ||
                                !selectionMode ||
                                current != uri ||
                                windowView == null
                        )
                            return@onMain
                        trail.clear()
                        trail.addAll(route)
                        if (
                            trail.firstOrNull()?.uri !=
                                com.infinifolder.storage.ContainerLinksProvider.ROOT
                        ) {
                            trail.clear()
                            trail.add(
                                Crumb(
                                    com.infinifolder.storage.ContainerLinksProvider.ROOT,
                                    "Virtual root",
                                )
                            )
                            current = com.infinifolder.storage.ContainerLinksProvider.ROOT
                            currentDisplayName = "Virtual root"
                            persistSelectionBreadcrumbs()
                            show(
                                com.infinifolder.storage.ContainerLinksProvider.ROOT,
                                "Virtual root",
                                resetRoot = true,
                            )
                            return@onMain
                        }
                        persistSelectionBreadcrumbs()
                        renderBreadcrumbs()
                    }
                },
                "InfiniSelectBreadcrumbs",
            )
            .start()
    }

    private fun persistSelectionBreadcrumbs() {
        if (embedded) return
        if (!selectionMode) return
        val startUri = selectionStartUri ?: return
        val rootUri = selectionRootUri()
        val encoded =
            SelectionBreadcrumbState.encode(
                startUri,
                trail.map { SelectionBreadcrumb(it.uri.toString(), it.name) },
                rootUri.toString(),
            )
        if (encoded == null) {
            com.infinifolder.storage.DiagnosticLog.record(
                "floating.selector.breadcrumb-state-invalid"
            )
            return
        }
        getSharedPreferences("browser", MODE_PRIVATE)
            .edit()
            .putString(selectionBreadcrumbsKey, encoded)
            .commit()
    }

    private fun buildSelectionBreadcrumbs(uri: Uri, displayName: String): List<Crumb> {
        val rootUri = selectionRootUri()
        val virtualRoot = Crumb(rootUri, "Virtual root")
        if (uri == rootUri) return listOf(virtualRoot)
        val browserLocation = BrowserLocations.find(uri)
        if (browserLocation?.key == "network") {
            return listOf(virtualRoot) + NetworkConnectionsDirectory.directoryBreadcrumbRoute(runtime)
                .map { (location, name) -> Crumb(location, name) }
        }
        if (browserLocation != null) return listOf(virtualRoot, Crumb(uri, displayName))
        NetworkConnectionsDirectory.breadcrumbRoute(runtime, uri, displayName)?.let { networkRoute ->
            return listOf(virtualRoot) + networkRoute.map { (location, name) -> Crumb(location, name) }
        }
        SafLocationsDirectory.breadcrumbRoute(this, runtime, uri, displayName)?.let { safRoute ->
            return listOf(virtualRoot) + safRoute.map { (location, name) -> Crumb(location, name) }
        }

        val route = mutableListOf<Crumb>() // current folder toward the provider root
        val visited = hashSetOf<String>()
        var cursorUri = uri
        var cursorName = displayName
        var ref = runtime.provider.refForUri(uri)
        var depth = 0
        while (ref != null && depth++ < 128) {
            val key = "${ref.providerId}:${ref.documentId}"
            if (!visited.add(key)) break
            route += Crumb(cursorUri, cursorName)

            val parentRef = (runtime.provider.parent(ref) as? ProviderResult.Success)?.value
            if (parentRef != null) {
                // ResourceRef.documentId is opaque; stat the parent to obtain its
                // navigable URI and user-facing name.
                val parentEntry =
                    (runtime.provider.stat(parentRef) as? ProviderResult.Success)?.value ?: break
                ref = parentRef
                cursorUri = parentEntry.uri
                cursorName =
                    parentEntry.metadata.name.ifBlank { cursorUri.lastPathSegment ?: "Storage" }
                continue
            }

            // An archive's root is a child of the archive file, whose own parent
            // chain leads back to a virtual-root storage location.
            if (
                ArchiveUri.isArchiveUri(cursorUri) && ArchiveUri.getEntryPath(cursorUri).isEmpty()
            ) {
                val sourceUri = ArchiveUri.getSourceUri(cursorUri)
                val sourceRef = sourceUri?.let(runtime.provider::refForUri)
                if (sourceUri != null && sourceRef != null) {
                    if (runtime.usbDrives.isDrive(sourceUri)) {
                        cursorUri = com.infinifolder.storage.UsbDriveProvider.ROOT
                        ref = runtime.provider.refForUri(cursorUri)
                        cursorName = "Raw USB drives"
                    } else {
                        ref = sourceRef
                        cursorUri = sourceUri
                        cursorName = sourceUri.lastPathSegment ?: "Archive"
                    }
                    continue
                }
            }
            break
        }
        if (route.isEmpty()) return listOf(virtualRoot, Crumb(uri, displayName))

        val roots = runCatching { selectionRootEntries() }.getOrDefault(emptyList())
        val matchedRoot =
            roots.firstOrNull { root -> route.any { sameBreadcrumbUri(it.uri, root.uri) } }
        val rootIndex =
            matchedRoot?.let { root -> route.indexOfLast { sameBreadcrumbUri(it.uri, root.uri) } }
                ?: -1
        return if (matchedRoot != null && rootIndex >= 0) {
            buildList {
                add(virtualRoot)
                add(Crumb(matchedRoot.uri, matchedRoot.metadata.name))
                route.take(rootIndex).asReversed().forEach(::add)
            }
        } else listOf(virtualRoot) + route.asReversed()
    }

    private fun sameBreadcrumbUri(first: Uri, second: Uri): Boolean =
        first.normalizeScheme().toString() == second.normalizeScheme().toString()

    private fun renderBreadcrumbs() {
        root.findViewWithTag<View>("embedded-actions")?.let(root::removeView)
        locationChanged(current, trail.size > 1)
        breadcrumbs.removeAllViews()
        currentSpaceProfileView = null
        val profileGeneration = ++spaceProfileGeneration
        val theme = ThemeManager.activeTheme
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).roundToInt()
        trail.toList().forEachIndexed { index, crumb ->
            if (index > 0)
                breadcrumbs.addView(
                    TextView(this).apply {
                        text = "›"
                        textSize = 16f
                        setTextColor(theme.toolbarText)
                        gravity = Gravity.CENTER
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    },
                    LinearLayout.LayoutParams(dp(14), -1),
                )
            val currentCrumb = index == trail.lastIndex
            if (currentCrumb) {
                val outlineColor = if (theme.isDark) Color.WHITE else Color.BLACK
                val profile = DiskSpaceProfile.createView(this, outlineColor)
                val crumbView = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_VERTICAL
                    isClickable = true
                    isFocusable = true
                    setPadding(dp(5), dp(2), dp(5), dp(2))
                    contentDescription = "Current folder: ${crumb.name}"
                    addView(TextView(this@FolderBrowserController).apply {
                        text = crumb.name
                        textSize = TOOLBAR_HEIGHT_DP * .38f
                        setTypeface(typeface, android.graphics.Typeface.BOLD)
                        gravity = Gravity.CENTER_VERTICAL
                        includeFontPadding = false
                        maxLines = 1
                        maxEms = 22
                        ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                        setTextColor(theme.toolbarText)
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    })
                    addView(profile)
                    setOnClickListener { show(crumb.uri, crumb.name) }
                }
                installTitleBarFallbackDrag(crumbView, currentCrumbHandle = true, copyLocation = crumb.uri)
                currentSpaceProfileView = profile
                breadcrumbs.addView(crumbView, LinearLayout.LayoutParams(-2, -1))
                loadSpaceProfile(crumb.uri, profile, profileGeneration)
            } else {
                val ancestorCrumb = TextView(this).apply {
                        text = crumb.name
                        textSize = TOOLBAR_HEIGHT_DP * .38f
                        gravity = Gravity.CENTER_VERTICAL
                        includeFontPadding = false
                        maxLines = 1
                        maxEms = 22
                        ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                        setPadding(dp(5), 0, dp(5), 0)
                        setTextColor(theme.toolbarText)
                        contentDescription =
                            if (index == 0) "Root container: ${crumb.name}" else "Go to ${crumb.name}"
                        tooltipText = crumb.name
                        setOnClickListener { show(crumb.uri, crumb.name) }
                    }
                installTitleBarFallbackDrag(ancestorCrumb, copyLocation = crumb.uri)
                breadcrumbs.addView(ancestorCrumb, LinearLayout.LayoutParams(-2, -1))
            }
        }
        breadcrumbScroll.post { breadcrumbScroll.fullScroll(View.FOCUS_RIGHT) }
    }

    private fun loadSpaceProfile(uri: Uri, view: FrameLayout, generation: Long) {
        val ref = runtime.provider.refForUri(uri) ?: return
        Thread {
            if (generation != spaceProfileGeneration || current != uri || windowView == null) return@Thread
            val info = runCatching {
                (runtime.provider.fileSystemInfo(ref) as? ProviderResult.Success)?.value
            }.getOrNull()
            val badge = DiskSpaceProfile.create(this, info)
            onMain {
                if (generation != spaceProfileGeneration || current != uri ||
                    currentSpaceProfileView !== view || windowView == null) return@onMain
                if (badge == null) {
                    view.visibility = View.GONE
                } else {
                    DiskSpaceProfile.apply(view, badge)
                    view.visibility = View.VISIBLE
                }
            }
        }.start()
    }

    private fun windowDragTouchListener(
        acceptDown: (View, MotionEvent) -> Boolean = { _, _ -> true },
        clickOnTap: Boolean = false,
        longPressOnHold: Boolean = false,
    ): View.OnTouchListener {
        var active = false
        var moved = false
        var startRawX = 0f
        var startRawY = 0f
        var startWindowX = 0
        var startWindowY = 0
        val touchSlop = android.view.ViewConfiguration.get(this).scaledTouchSlop
        if (embedded) return View.OnTouchListener { _, _ -> false }
        return View.OnTouchListener { handle, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    active = acceptDown(handle, event)
                    moved = false
                    if (active) {
                        startRawX = event.rawX
                        startRawY = event.rawY
                        // Layout params are in the overlay's TOP|LEFT coordinate space.
                        startWindowX = params.x
                        startWindowY = params.y
                        handle.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    active
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!active) return@OnTouchListener false
                    val deltaX = (event.rawX - startRawX).roundToInt()
                    val deltaY = (event.rawY - startRawY).roundToInt()
                    if (
                        !moved &&
                            maxOf(kotlin.math.abs(deltaX), kotlin.math.abs(deltaY)) >= touchSlop
                    )
                        moved = true
                    if (moved) {
                        val bounds = displayBounds()
                        params.x =
                            (startWindowX + deltaX).coerceIn(
                                0,
                                (bounds.width() - root.width).coerceAtLeast(0),
                            )
                        params.y =
                            (startWindowY + deltaY).coerceIn(
                                0,
                                (bounds.height() - root.height).coerceAtLeast(0),
                            )
                        runCatching { updateWindowLayout() }
                            .onFailure { error ->
                                com.infinifolder.storage.DiagnosticLog.record(
                                    "floating.window.move-failed",
                                    error = error,
                                )
                            }
                    }
                    true
                }
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL -> {
                    if (!active) return@OnTouchListener false
                    active = false
                    handle.parent?.requestDisallowInterceptTouchEvent(false)
                    if (moved) saveWindowPlacement()
                    else if (event.actionMasked == MotionEvent.ACTION_UP && clickOnTap) {
                        val held = event.eventTime - event.downTime >= ViewConfiguration.getLongPressTimeout()
                        if (!longPressOnHold || !held || !handle.performLongClick()) handle.performClick()
                    }
                    true
                }
                else -> active
            }
        }
    }

    /** Expand the short current-crumb drag area into the title bar's right side when needed. */
    private fun installTitleBarFallbackDrag(view: View, currentCrumbHandle: Boolean = false, copyLocation: Uri? = null) {
        copyLocation?.let { uri ->
            view.setOnLongClickListener { com.infinifolder.BreadcrumbClipboard.copy(this, runtime.local, uri) }
        }
        view.setOnTouchListener(
            windowDragTouchListener(
                acceptDown = { handle, event ->
                    (currentCrumbHandle && event.x >= handle.width / 2f) ||
                        (currentCrumbDragHandleIsNarrow() && isInTitleBarRightHalf(handle, event))
                },
                clickOnTap = true,
                longPressOnHold = copyLocation != null,
            )
        )
    }

    private fun isInTitleBarRightHalf(view: View, event: MotionEvent): Boolean {
        val titleBar = toolbar ?: return false
        val viewPosition = IntArray(2)
        val titlePosition = IntArray(2)
        view.getLocationOnScreen(viewPosition)
        titleBar.getLocationOnScreen(titlePosition)
        return viewPosition[0] + event.x - titlePosition[0] >= titleBar.width / 2f
    }

    private fun currentCrumbDragHandleIsNarrow(): Boolean {
        if (!::breadcrumbs.isInitialized || !::root.isInitialized) return false
        val currentCrumb =
            (breadcrumbs.childCount - 1 downTo 0)
                .map(breadcrumbs::getChildAt)
                .firstOrNull { it.isClickable } ?: return false
        val windowWidth = root.width.takeIf { it > 0 } ?: params.width
        val currentCrumbDragWidth = currentCrumb.width.takeIf { it > 0 }?.div(2) ?: 0
        return currentCrumbDragWidth < windowWidth / 2
    }

    /**
     * Preserve the full browser's ordering, then merge in the current virtual-root destinations so
     * newly added shortcuts also appear in a filtered selector.
     */
    private fun selectionRootEntries(): List<ResourceEntry> {
        val prefs = getSharedPreferences("browser", MODE_PRIVATE)
        val savedRoot = prefs.getString("floating_selector_virtual_root_v1", null)
        val savedEntries =
            if (savedRoot != null)
                runCatching {
                        val rows = org.json.JSONArray(savedRoot)
                        buildList {
                            for (index in 0 until rows.length()) {
                                val row = rows.getJSONObject(index)
                                val uri = Uri.parse(row.getString("uri"))
                                val name = row.getString("name")
                                if (NetworkConnectionsDirectory.isConnectionLink(uri.toString(), runtime.connections.list())) continue
                                val ref = runtime.provider.refForUri(uri)
                                if (ref == null) {
                                    if (BrowserLocations.find(uri) != null)
                                        add(
                                            ResourceEntry(
                                                ResourceRef("browser-location", uri.toString()),
                                                ResourceMetadata(
                                                    name,
                                                    "vnd.android.document/directory",
                                                    null,
                                                    null,
                                                    true,
                                                ),
                                                uri,
                                            )
                                        )
                                    continue
                                }
                                val entry =
                                    if (ref.providerId == runtime.containerLinks.id) {
                                        (runtime.containerLinks.stat(ref)
                                                as? ProviderResult.Success)
                                            ?.value
                                    } else null
                                add(
                                    entry?.copy(metadata = entry.metadata.copy(name = name))
                                        ?: ResourceEntry(
                                            ref,
                                            ResourceMetadata(
                                                name,
                                                "vnd.android.document/directory",
                                                null,
                                                null,
                                                true,
                                            ),
                                            uri,
                                        )
                                )
                            }
                        }
                    }
                    .onFailure { error ->
                        com.infinifolder.storage.DiagnosticLog.record(
                            "floating.selector.root-snapshot.invalid",
                            error = error,
                        )
                    }
                    .getOrNull()
            else null

        // Build a live root list as well as reading the saved presentation. The snapshot
        // preserves the browser's order, while the live list contributes shortcuts added
        // since the last full-browser render (for example, new virtual locations).
        val result = mutableListOf<ResourceEntry>()
        val seen = mutableSetOf<String>()
        val hidden = prefs.getStringSet("hidden_virtual_root_locations_v1", emptySet()).orEmpty()
        val directoryMime = "vnd.android.document/directory"

        fun visible(key: String) = key !in hidden

        fun location(key: String, name: String, detail: String = ""): ResourceEntry {
            val uri = BrowserLocations.uri(key)!!
            return ResourceEntry(
                ResourceRef("browser-location", uri.toString()),
                ResourceMetadata(
                    name,
                    directoryMime,
                    null,
                    null,
                    true,
                    readError = detail.takeIf(String::isNotBlank),
                ),
                uri,
            )
        }

        fun addRoot(uri: Uri?, name: String, detail: String = "") {
            uri ?: return
            val key = uri.normalizeScheme().toString()
            if (!seen.add(key)) return
            val ref = runtime.provider.refForUri(uri) ?: return
            result +=
                ResourceEntry(
                    ref,
                    ResourceMetadata(
                        name,
                        directoryMime,
                        null,
                        null,
                        true,
                        readError = detail.takeIf(String::isNotBlank),
                    ),
                    uri,
                )
        }

        val localAccess = runtime.local.hasAccess()
        if (visible("internal_shared")) {
            if (localAccess)
                addRoot(runtime.local.rootUri, "Internal shared storage", "Shared folders")
            else
                result +=
                    location(
                        "internal_shared",
                        "Internal shared storage",
                        "Allow storage access to browse shared folders",
                    )
        }

        // Include mounted secondary volumes when the app has direct access. Persisted
        // SAF grants are grouped under the dedicated SAF locations directory below.
        if (localAccess)
            runCatching {
                getSystemService(StorageManager::class.java)
                    ?.storageVolumes
                    .orEmpty()
                    .filterNot { it.isPrimary }
                    .forEach { volume ->
                        val directory =
                            if (android.os.Build.VERSION.SDK_INT >= 30) volume.directory else null
                        if (
                            volume.state == Environment.MEDIA_MOUNTED &&
                                directory?.canRead() == true
                        ) {
                            addRoot(runtime.local.uriFor(directory), volume.getDescription(this))
                        }
                    }
            }

        if (visible("network"))
            result += location("network", "Network", "Saved connections with configured access")
        if (visible("raw_usb"))
            addRoot(com.infinifolder.storage.UsbDriveProvider.ROOT, "Raw USB drives")

        runCatching {
            val ref =
                runtime.containerLinks.refForUri(
                    com.infinifolder.storage.ContainerLinksProvider.ROOT
                ) ?: return@runCatching
            (runtime.containerLinks.list(ref) as? ProviderResult.Success)
                ?.value
                ?.filterNot { NetworkConnectionsDirectory.isConnectionLink(runtime, it) }
                ?.let(result::addAll)
        }
        if (visible("pin_board") && localAccess) {
            val pinBoardUri =
                runtime.local.uriFor(
                    java.io.File(runtime.local.store.root, PinBoardDirectory.RELATIVE_PATH)
                )
            val pinBoardRef = runtime.provider.refForUri(pinBoardUri)
            if (pinBoardRef != null && runtime.provider.stat(pinBoardRef) is ProviderResult.Success)
                addRoot(pinBoardUri, "Pinboard")
        } else if (visible("pin_board"))
            result += location("pin_board", "Pinboard", "Requires internal storage access")

        if (visible("application_public"))
            result +=
                location(
                    "application_public",
                    "Application public",
                    "Storage exposed by installed apps",
                )
        if (visible("installed_apps"))
            addRoot(com.infinifolder.apps.AppsUri.ROOT_URI, "Installed Applications")

        if (visible("saf_locations"))
            result += location("saf_locations", "SAF", "Folders granted through Android's storage picker")

        val snapshot = savedEntries ?: return result
        val liveByUri = result.associateBy { it.uri.normalizeScheme().toString() }
        val merged = ArrayList<ResourceEntry>(snapshot.size + result.size)
        val included = HashSet<String>(snapshot.size + result.size)
        snapshot.forEach { saved ->
            val locationKey = BrowserLocations.find(saved.uri)?.key
            if (locationKey != null && locationKey in hidden) return@forEach
            val key = saved.uri.normalizeScheme().toString()
            if (included.add(key)) {
                // Prefer the freshly resolved provider reference, retaining the name
                // from the browser snapshot when it carries a user-facing label.
                val current = liveByUri[key]
                merged +=
                    if (current != null && saved.metadata.name.isNotBlank()) {
                        current.copy(metadata = current.metadata.copy(name = saved.metadata.name))
                    } else current ?: saved
            }
        }
        result.forEach { current ->
            if (included.add(current.uri.normalizeScheme().toString())) merged += current
        }
        return merged
    }

    /**
     * This is the same AppDocumentSources discovery used by the full browser's Application public
     * page.
     */
    private fun selectionApplicationPublicEntries(): List<ResourceEntry> =
        com.infinifolder.storage.AppDocumentSources(this).discover().mapNotNull { source ->
            val uri = source.granted ?: return@mapNotNull null
            val ref = runtime.provider.refForUri(uri) ?: return@mapNotNull null
            val entry =
                (runtime.provider.stat(ref) as? ProviderResult.Success)?.value
                    ?: return@mapNotNull null
            entry.copy(metadata = entry.metadata.copy(name = source.title, isDirectory = true))
        }

    private fun containerName(uri: Uri): String {
        var location = uri
        repeat(16) {
            if (!ArchiveUri.isArchiveUri(location))
                return runtime.usbDrives.label(location) ?: location.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                    ?: "Container"
            ArchiveUri.getEntryPath(location)
                .trimEnd('/')
                .substringAfterLast('/')
                .takeIf { it.isNotBlank() }
                ?.let {
                    return it
                }
            location =
                runCatching { ArchiveUri.getSourceUri(location) }.getOrNull() ?: return "Container"
        }
        return "Container"
    }

    private fun refreshContainerIcon(uri: Uri) {
        val ref = runtime.provider.refForUri(uri) ?: return
        val name = currentDisplayName ?: containerName(uri)
        val entry = ResourceEntry(ref,
            com.infinifolder.model.ResourceMetadata(name, "", null, null, true), uri)
        val size = ((TOOLBAR_HEIGHT_DP - 12) * resources.displayMetrics.density).roundToInt()
        com.infinifolder.ResourceArtworkCache.sourceExecutor(entry).execute {
            val artwork = runCatching { iconResolver.resolve(entry, size) }.getOrNull() ?: return@execute
            onMain { if (current == uri && windowView != null) showContainerIcon(artwork) }
        }
    }

    private fun showContainerIcon(artwork: ResourceIconResolver.Icon?) {
        if (artwork == null && containerIcon.childCount == 0) {
            com.infinifolder.NetworkConnectionBadge.attach(containerIcon, target = current)
            return
        }
        val displayedArtwork = (0 until containerIcon.childCount).asSequence()
            .mapNotNull { containerIcon.getChildAt(it).tag as? ResourceIconResolver.Icon }
            .firstOrNull()
        if (artwork != null && displayedArtwork == artwork) return
        containerIcon.removeAllViews()
        val view =
            artwork?.bitmap?.let { bitmap ->
                com.infinifolder.theme.IconImageView(this).apply {
                    tag = artwork
                    setImageBitmap(bitmap)
                    scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                    val padding = (2 * resources.displayMetrics.density).roundToInt()
                    setPadding(padding, padding, padding, padding)
                }
            }
                ?: TextView(this).apply {
                    tag = artwork
                    text = artwork?.fallback ?: "📁"
                    textSize = TOOLBAR_HEIGHT_DP * 0.5f
                    gravity = Gravity.CENTER
                    includeFontPadding = false
                    setTextColor(ThemeManager.activeTheme.textPrimary)
                }
        containerIcon.addView(view, android.widget.FrameLayout.LayoutParams(-1, -1))
        com.infinifolder.NetworkConnectionBadge.attach(containerIcon, target = current)
    }

    private fun missingProgramTarget(entry: ResourceEntry): Boolean {
        val target = if (AppsUri.isAppUri(entry.uri)) entry.uri else iconResolver.peekShortcut(entry)?.targetUri
            ?.let { runCatching { Uri.parse(it) }.getOrNull() }
            ?.takeIf { AppsUri.isAppUri(it) }
        val packageName = target?.let(AppsUri::getPackageName) ?: return false
        return runCatching { packageManager.getApplicationInfo(packageName, 0) }.isFailure
    }

    private fun readShortcutDisplayNames(entries: List<ResourceEntry>): Map<ResourceRef, String> =
        buildMap {
            for (entry in entries) {
                val metadata = entry.metadata
                if (metadata.isHidden || metadata.isDirectory ||
                    !ShortcutInfo.isShortcut(metadata.name, metadata.mimeType)
                ) continue
                val shortcut = runCatching { iconResolver.shortcutInfo(entry) }.getOrNull() ?: continue
                val label = shortcut.displayNameOverride?.takeIf(String::isNotBlank)
                    ?: metadata.name.substringBeforeLast('.')
                put(entry.ref, label)
            }
        }

    private fun render(entries: List<ResourceEntry>, freshListing: Boolean = false) {
        if (launcherDrag != null) return // Keep the native drag source attached.
        currentEntries = entries
        entryIconRefreshers.clear()
        val iconGeneration = ++renderGeneration
        val iconIndex = java.util.concurrent.CompletableFuture<Unit>()
        val parent = current
        val complete = currentListingComplete
        grid.postOnAnimation {
            grid.post {
                if (iconGeneration != renderGeneration || windowView == null)
                    iconIndex.complete(Unit)
                else
                    com.infinifolder.ResourceArtworkCache.reads.execute {
                        try {
                            com.infinifolder.ResourceIconSidecars.observe(
                                entries,
                                parent,
                                complete = complete,
                                fresh = freshListing,
                            )
                        } catch (error: Exception) {
                            com.infinifolder.storage.DiagnosticLog.record(
                                "artwork.floating-index.failed",
                                error = error,
                            )
                        } finally {
                            iconIndex.complete(Unit)
                        }
                    }
            }
        }
        pendingIcons.clear()
        entryIconRefreshers.clear()
        clearDockInsertionPreview()
        dragItems.clear()
        scroll.isRefreshing = false
        largeEntrySurface = null
        grid.removeAllViews()
        val stripStart = restoreStripX ?: strip.scrollX
        restoreStripX = null
        stripItems.removeAllViews()
        val density = resources.displayMetrics.density
        val availableWidthPx = root.width.takeIf { it > 0 }
            ?: params.width.takeIf { it > 0 }
            ?: resources.displayMetrics.widthPixels
        val availableWidthDp = (availableWidthPx / density).toInt().coerceAtLeast(1)
        val horizontal = if (horizontalStrip) {
            stripIcons ?: dockSlotWidthDp?.let { (availableWidthDp / it).coerceAtLeast(1) }
                ?: automaticDockIconCount(availableWidthDp, dockHeightDp ?: (root.height / density).toInt())
        } else null
        val cardIconMode = horizontal != null || iconMode
        val cardIconDp = if (horizontal != null) {
            val paneHeightDp = dockHeightDp ?: (root.height / density).toInt()
            minOf(
                (paneHeightDp - 32).coerceIn(24, 128),
                dockSlotWidthDp?.let { (it - 12).coerceAtLeast(24) } ?: 128,
            )
        } else iconDp
        val columns =
            if (horizontal != null) {
                if (stripIcons == null) horizontal
                else maxOf(horizontal, availableWidthDp / 72).coerceAtMost(maxOf(1, availableWidthDp / 40))
            } else if (iconMode) FileViewGrid.columns((params.width / density).roundToInt(), iconDp, viewMode == BrowserViewMode.STAGGERED) else 1
        val staggered = horizontal == null && viewMode == BrowserViewMode.STAGGERED
        val staggeredLabelWidthPx =
            if (staggered) FileViewGrid.staggeredLabelWidthPx(params.width, columns, density) else 0
        val cellHeight = when {
            !iconMode -> FileEntryCard.listRowHeightPx(this)
            staggered -> FileViewGrid.staggeredRowHeightPx(iconDp, density)
            else -> ((iconDp + 48) * density).roundToInt()
        }
        val cellWidth = if (horizontal != null) {
            maxOf(availableWidthPx / columns, ((cardIconDp + 12) * density).roundToInt())
        } else availableWidthPx / columns
        dockInsertionSlotWidthPx = cellWidth.coerceAtLeast(1).takeIf { horizontal != null } ?: 0
        dockVisibleSlots = columns.takeIf { horizontal != null } ?: 0
        val preferences = getSharedPreferences("browser", MODE_PRIVATE)
        val directorySortKey = directoryPresentation?.sortKey
        val sortKey = directorySortKey ?: if (embedded && sortByModified) "modified" else BrowserDefaults.sortKey(this)
        val descending = directoryPresentation?.sortDescending
            ?: if (embedded && sortByModified) true else BrowserDefaults.sortDescending(this)
        val lastUsed = if (sortKey == "last_used") ResourceUsageHistory.lastUsed(this, entries.map { it.ref }) else emptyMap()
        val visibleRows =
            if (handlesWorkspaceHold()) entries.filterNot { it.metadata.isHidden }
                .sortedWith(compareBy<ResourceEntry, String>(String.CASE_INSENSITIVE_ORDER) {
                    shortcutDisplayNames[it.ref] ?: it.metadata.name
                }.thenBy { it.metadata.name })
            else if (horizontal != null) entries.filterNot { it.metadata.isHidden }
                .sortedBy { it.metadata.name.lowercase(java.util.Locale.ROOT) }
            else if (selectionMode && current == com.infinifolder.storage.ContainerLinksProvider.ROOT)
                entries.filterNot { it.metadata.isHidden }
            else FileViewGrid.sortedEntries(
                entries,
                showHidden = false,
                sortKey,
                descending,
                lastUsedAt = { lastUsed[it.ref] ?: 0L },
            )
        // Virtual-root entries are navigation shortcuts (storage, network,
        // applications, and other providers), not candidate media files. Keep
        // every shortcut visible so a filtered viewer can still reach its sources.
        val rows =
            if (
                selectionMode &&
                    hideUnsupportedSelectionFiles &&
                    current != com.infinifolder.storage.ContainerLinksProvider.ROOT
            )
                visibleRows.filter(::isVisibleInFilteredSelection)
            else visibleRows
        val makeCard: (ResourceEntry) -> View = { entry ->
            val appCount = when {
                AppsUri.isCategoryUri(entry.uri) -> runtime.apps.getCategoryAppCount(entry.metadata.name)
                AppsUri.isRoot(entry.uri) -> runtime.apps.getCategories().sumOf(runtime.apps::getCategoryAppCount)
                else -> null
            }
            val missingProgram = missingProgramTarget(entry)
            val card = FileEntryCard(this, entry, cardIconMode, cardIconDp,
                ThemeManager.activeTheme.isDark, applicationCount = appCount,
                missingProgramInitially = missingProgram,
                showLinkBadge = com.infinifolder.LinkBadgePresentation.show(runtime.local, current),
                notificationBadgeOwnerPackage = viewModeOwnerPackage)
            val pixelSize = ((if (cardIconMode) cardIconDp else 44) * density).roundToInt()
            val cachedFirstFrame = iconResolver.peekCached(entry, pixelSize)
            val initialIcon = FileIconView.createDefault(this, entry, entry.metadata, cardIconMode, cardIconDp).apply {
                if (cachedFirstFrame != null) {
                    tag = cachedFirstFrame
                    if (cachedFirstFrame.bitmap != null) setImageBitmap(cachedFirstFrame.bitmap)
                    else setImageDrawable(null)
                }
            }
            val icon = card.attachIcon(initialIcon)
            com.infinifolder.UsbDriveActions.attachLock(icon, runtime, entry.uri) { anchor ->
                toggleUsbDrive(entry, anchor)
            }
            val shortcutLabel = shortcutDisplayNames[entry.ref]
            val labelWidth =
                if (horizontal != null && rows.size in 1..columns)
                    availableWidthPx / rows.size
                else cellWidth
            card.addLabels(
                shortcutLabel ?: entry.metadata.name,
                entry.metadata.isDirectory,
                if (staggered) 0 else (labelWidth - 4 * density).roundToInt().coerceAtLeast(36),
                "",
                staggeredLabelWidthPx,
            )
            fun applyArtwork(resolved: ResourceIconResolver.Icon) {
                icon.removeViewAt(0)
                icon.tag = resolved
                val artwork: View =
                    resolved.bitmap?.let { bitmap ->
                        com.infinifolder.theme.IconImageView(this).apply {
                            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                            setImageBitmap(bitmap)
                        }
                    }
                        ?: TextView(this).apply {
                            text = resolved.fallback
                            textSize = (if (cardIconMode) cardIconDp else 44) * .72f
                            gravity = Gravity.CENTER
                            includeFontPadding = false
                        }
                icon.addView(
                    artwork,
                    0,
                    android.widget.FrameLayout.LayoutParams(-1, -1, Gravity.CENTER),
                )
                card.nameView.setFileName(shortcutLabel ?: resolved.label, resolved.directory)
            }
            var authoritativeApplied = cachedFirstFrame?.bitmap != null
            val startIconResolution: () -> Unit = {
                        iconIndex.whenComplete { _, _ ->
                            com.infinifolder.ResourceArtworkCache.reads.execute cacheRead@{
                                if (iconGeneration != renderGeneration || windowView == null)
                                    return@cacheRead
                                val iconRevision = iconResolver.revision()
                                val cacheKey =
                                    "${entry.ref}:${entry.metadata.name}:${entry.metadata.sizeBytes}:${entry.metadata.modifiedAtMillis}:${iconRevision}:$pixelSize"
                                val saved = iconResolver.cached(entry, pixelSize)
                                if (saved != null) {
                                    onMain {
                                        if (
                                            !authoritativeApplied &&
                                                iconGeneration == renderGeneration &&
                                                windowView != null
                                        ) {
                                            authoritativeApplied = true
                                            applyArtwork(saved)
                                        }
                                    }
                                    if (!iconResolver.needsResolution(entry)) return@cacheRead
                                }
                                if (saved == null && entry.metadata.isDirectory) {
                                    val baseline =
                                        iconResolver
                                            .directoryTheme(entry, pixelSize)
                                            .copy(pending = true)
                                    onMain {
                                        if (
                                            !authoritativeApplied &&
                                                iconGeneration == renderGeneration &&
                                                windowView != null
                                        )
                                            applyArtwork(baseline)
                                    }
                                }
                                val sourceWorker =
                                    com.infinifolder.ResourceArtworkCache.sourceExecutor(entry)
                                sourceWorker.execute sourceRead@{
                                    if (iconGeneration != renderGeneration || windowView == null)
                                        return@sourceRead
                                    val resolved =
                                        runCatching {
                                                iconResolver.resolve(
                                                    entry,
                                                    pixelSize,
                                                    deferCacheWrite = true,
                                                )
                                            }
                                            .getOrNull()
                                    if (resolved != null) {
                                        onMain {
                                            if (
                                                iconGeneration == renderGeneration &&
                                                    windowView != null
                                            ) {
                                                authoritativeApplied = true
                                                applyArtwork(resolved)
                                            }
                                        }
                                    }
                                }
                            }
                        }
            }
            pendingIcons.add(card.container to startIconResolution)
            entryIconRefreshers[entry.uri] = card.container to startIconResolution
            val dragItem = DragItem(card.container, icon, entry, card.nameView, card.metaView)
            dragItems += dragItem
            val entryKey = entry.uri.toString()
            card.container.alpha = (if (entryKey in selectedEntries) 0.58f else 1f) *
                (if (missingProgram) 0.5f else 1f)
            card.container.setOnClickListener {
                if (runtime.usbDrives.isDrive(entry.uri)) {
                    openUsbDrive(entry)
                    return@setOnClickListener
                }
                if (horizontal != null && openEmbeddedSelections) {
                    ResourceUsageHistory.record(this@FolderBrowserController, entry.ref)
                    openLinkedUri(entry.uri)
                    return@setOnClickListener
                }
                if (
                    ArchiveNavigationPolicy.shouldToggleMultipleSelection(
                        selectionMode = selectionMode,
                        allowMultiple = selectionAllowMultiple,
                        isDirectory = entry.metadata.isDirectory,
                        isBrowsableContainer = isBrowsableSelectionContainer(entry),
                        isLink = com.infinifolder.storage.LinkResolver.kind(entry.metadata) != null,
                    )
                )
                    toggleSelection(entry, card.container)
                else {
                    ResourceUsageHistory.record(this@FolderBrowserController, entry.ref)
                    activate(entry)
                }
            }
            card.container.setOnLongClickListener {
                if (runtime.usbDrives.isDrive(entry.uri)) {
                    toggleUsbDrive(entry, card.container)
                    return@setOnLongClickListener true
                }
                if (horizontal != null && openEmbeddedSelections &&
                    callerFileActions.singleOrNull()?.id == DOCK_CONFIGURATION_ACTION
                ) {
                    selectEntry(entry, DOCK_CONFIGURATION_ACTION)
                    true
                } else if (LauncherFileDrags.attached && usesLauncherTouch()) {
                    showLauncherEntryActions(entry, card.container)
                    true
                } else if (horizontal != null && openEmbeddedSelections && callerFileActions.isNotEmpty()) {
                    showLauncherEntryActions(entry, card.container)
                    true
                } else if (horizontal != null && openEmbeddedSelections) {
                    parent?.let { launchInMain(it, inApp = true) }
                    true
                } else if (selectionMode) handleSelectionLongPress(entry, card.container)
                else {
                    showLauncherEntryActions(entry, card.container)
                    true
                }
            }
            var blankRowTouch = false
            card.container.setOnTouchListener { _, event ->
                if (cardIconMode) {
                    blankRowTouch = false
                    false
                } else when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        blankRowTouch = !isCardContentHit(dragItem, event.x, event.y)
                        blankRowTouch
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        val handled = blankRowTouch
                        blankRowTouch = false
                        handled
                    }
                    else -> blankRowTouch
                }
            }
            card.container
        }
        if (horizontal != null) {
            val alignment = if (rows.size <= columns) Gravity.CENTER_HORIZONTAL else Gravity.LEFT
            stripItems.gravity = Gravity.CENTER_VERTICAL or alignment
            rows.forEach { entry ->
                val itemLayout =
                    if (rows.size <= columns) LinearLayout.LayoutParams(0, -2, 1f)
                    else LinearLayout.LayoutParams(cellWidth.coerceAtLeast(1), -2)
                stripItems.addView(makeCard(entry), itemLayout)
            }
            if (rows.isEmpty() && openEmbeddedSelections) {
                stripItems.addView(android.widget.Button(this).apply {
                    text = "Open folder in InfiniFolder"
                    isAllCaps = false
                    setOnClickListener { parent?.let { launchInMain(it, inApp = true) } }
                })
            }
            strip.post {
                if (iconGeneration == renderGeneration) {
                    strip.scrollTo(stripStart, 0)
                    loadVisibleIcons()
                }
            }
            return
        }
        val table =
            if (rows.size > 48)
                VirtualizedEntrySurface(
                        this,
                        rows,
                        columns,
                        cellHeight,
                        makeCard,
                        onCardRemoved = { _, card ->
                            pendingIcons.removeAll { it.first === card }
                            dragItems.removeAll { it.card === card }
                            entryIconRefreshers.entries.removeAll { it.value.first === card }
                        },
                        staggered = staggered,
                        iconSizeDp = iconDp,
                    )
                    .also { largeEntrySurface = it }
            else if (staggered)
                FileViewGrid.buildStaggered(
                    this,
                    rows.map(makeCard),
                    iconDp,
                    cellHeight,
                )
            else FileViewGrid.build(this, rows, columns, card = makeCard)
        grid.addView(table)
        grid.post {
            largeEntrySurface?.updateViewport(scroll.scrollY, scroll.height)
            loadVisibleIcons()
        }
        if (rows.isEmpty())
            grid.addView(
                TextView(this).apply {
                    text = "No files or folders were returned for this location."
                    setTextColor(ThemeManager.activeTheme.textPrimary)
                    setPadding(18, 28, 18, 12)
                }
            )
    }

    private fun automaticDockIconCount(widthDp: Int, heightDp: Int): Int {
        val iconDp = (heightDp - 32).coerceIn(24, 128)
        return (widthDp / (iconDp + 12)).coerceAtLeast(1)
    }

    private fun isCardContentHit(item: DragItem, x: Float, y: Float): Boolean {
        if (iconMode) return true
        val row = item.card as? ViewGroup ?: return false
        val iconBounds = android.graphics.Rect(0, 0, item.icon.width, item.icon.height)
        row.offsetDescendantRectToMyCoords(item.icon, iconBounds)
        if (iconBounds.contains(x.toInt(), y.toInt())) return true

        fun hitsVisibleText(text: TextView?): Boolean {
            if (text == null || text.text.isNullOrEmpty()) return false
            val layout = text.layout ?: return false
            val bounds = android.graphics.Rect(0, 0, text.width, text.height)
            row.offsetDescendantRectToMyCoords(text, bounds)
            var lineLeft = Float.POSITIVE_INFINITY
            var lineRight = Float.NEGATIVE_INFINITY
            for (line in 0 until layout.lineCount) {
                lineLeft = minOf(lineLeft, layout.getLineLeft(line))
                lineRight = maxOf(lineRight, layout.getLineRight(line))
            }
            if (!lineLeft.isFinite() || !lineRight.isFinite() || lineRight <= lineLeft) return false
            val slop = (3 * resources.displayMetrics.density).roundToInt()
            val left = bounds.left + text.compoundPaddingLeft + lineLeft - slop
            val right = bounds.left + text.compoundPaddingLeft + lineRight + slop
            val top = bounds.top + text.compoundPaddingTop - slop
            val bottom = bounds.top + text.compoundPaddingTop + layout.height + slop
            return x >= left && x <= right && y >= top && y <= bottom
        }

        return hitsVisibleText(item.name) || hitsVisibleText(item.metadata)
    }

    private fun usesLauncherTouch() = openEmbeddedSelections || (!embedded && !selectionMode)

    private fun launcherSurface() = when {
        !embedded -> LauncherFileDrags.FLOATING
        handlesWorkspaceHold() -> LauncherFileDrags.PROGRAMS
        else -> LauncherFileDrags.DOCK
    }

    private fun launcherItemAt(x: Float, y: Float, contentOnly: Boolean = false): DragItem? {
        val visible = android.graphics.Rect()
        return dragItems.lastOrNull { item ->
            val bounds = com.infinifolder.BrowserViewCoordinates.boundsIn(root, item.card)
            if (bounds == null) false else {
                val localX = x - bounds.left
                val localY = y - bounds.top
                item.card.isShown && item.card.getLocalVisibleRect(visible) &&
                    visible.contains(localX.toInt(), localY.toInt()) &&
                    (!contentOnly || iconMode || horizontalStrip || isCardContentHit(item, localX, localY))
            }
        }
    }

    private fun launcherDragIcon(item: DragItem): Bitmap? = runCatching {
        val artwork = (item.icon as? ViewGroup)?.getChildAt(0) ?: item.icon
        val width = artwork.width
        val height = artwork.height
        if (width <= 0 || height <= 0) return null
        val scale = minOf(1f, 120f / maxOf(width, height))
        Bitmap.createBitmap((width * scale).roundToInt().coerceAtLeast(1),
            (height * scale).roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888).also {
            artwork.draw(Canvas(it).apply { scale(scale, scale) })
        }
    }.getOrNull()

    fun floatingLauncherDropTarget(x: Float, y: Float): LauncherFileDrags.Target? {
        if (embedded || selectionMode || launcherDrag != null || launcherTransferFlags != null || windowView?.isShown != true) return null
        val origin = IntArray(2)
        root.getLocationOnScreen(origin)
        return launcherDropTarget(x - origin[0], y - origin[1])
    }

    fun embeddedLauncherDropTarget(surface: String, x: Float, y: Float): LauncherFileDrags.Target? =
        if (embedded && openEmbeddedSelections && launcherSurface() == surface) launcherDropTarget(x, y) else null

    fun isEmbeddedDockSurface(): Boolean = embedded && launcherSurface() == LauncherFileDrags.DOCK

    fun updateDockInsertionPreview(x: Float, y: Float, active: Boolean) {
        if (!isEmbeddedDockSurface() || !horizontalStrip || !listingReady) {
            setDockInsertionPreview(null)
            return
        }
        val target = if (active) launcherDropTarget(x, y) else null
        setDockInsertionPreview(target?.dockPosition)
    }

    private fun launcherDropTarget(x: Float, y: Float): LauncherFileDrags.Target? {
        val directory = current ?: return null
        if (windowView?.isShown != true || x < 0 || y < 0 || x >= root.width || y >= root.height) return null
        // Launcher interop drops into the active surface, never into a nested folder.
        // InfiniFolder's own file-manager drop handling remains unchanged.
        val dockPosition = if (horizontalStrip && launcherSurface() == LauncherFileDrags.DOCK) {
            val rootOrigin = IntArray(2)
            root.getLocationOnScreen(rootOrigin)
            val screenX = rootOrigin[0] + x
            dragItems.indexOfFirst { item ->
                val origin = IntArray(2)
                item.card.getLocationOnScreen(origin)
                screenX < origin[0] + item.card.width / 2f - item.card.translationX
            }.let { if (it < 0) dragItems.size else it }
        } else null
        return LauncherFileDrags.Target(directory, folder = null, dockPosition = dockPosition)
    }

    private fun setDockInsertionPreview(position: Int?) {
        if (!::stripItems.isInitialized || !isEmbeddedDockSurface() || !horizontalStrip) {
            if (position == null) clearDockInsertionPreview()
            return
        }
        val cards = dragItems.map { it.card }
        val index = position?.coerceIn(0, cards.size)
        if (index == null) {
            clearDockInsertionPreview()
            return
        }

        val slotWidth = dockInsertionSlotWidthPx.takeIf { it > 0 }
            ?: cards.firstOrNull()?.width?.takeIf { it > 0 }
            ?: dp(72)
        if (cards.size <= dockVisibleSlots) {
            cards.forEach { card ->
                val itemParams = card.layoutParams as? LinearLayout.LayoutParams ?: return@forEach
                if (itemParams.width != slotWidth || itemParams.weight != 0f) {
                    itemParams.width = slotWidth
                    itemParams.weight = 0f
                    card.layoutParams = itemParams
                }
            }
        }
        val tail = dockInsertionTail ?: View(this).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            isEnabled = false
            background = GradientDrawable().apply {
                setColor((ThemeManager.activeTheme.accent and 0x00FFFFFF) or 0x40000000)
                cornerRadius = dp(8).toFloat()
            }
        }.also { dockInsertionTail = it }

        val existingIndex = stripItems.indexOfChild(tail)
        val layoutParams = tail.layoutParams as? LinearLayout.LayoutParams
        if (existingIndex != index || layoutParams == null || layoutParams.width != slotWidth) {
            if (existingIndex >= 0) stripItems.removeView(tail)
            stripItems.addView(
                tail,
                index.coerceAtMost(stripItems.childCount),
                LinearLayout.LayoutParams(slotWidth, -1),
            )
        }
        dockInsertionPreviewIndex = index

        val marker = dockInsertionMarker ?: GradientDrawable().apply {
            setColor(ThemeManager.activeTheme.accent)
        }.also {
            dockInsertionMarker = it
            stripItems.overlay.add(it)
        }
        stripItems.post {
            if (tail.parent !== stripItems || dockInsertionPreviewIndex != index) return@post
            val edge = tail.left + tail.translationX
            marker.setBounds(
                (edge - dp(2)).roundToInt().coerceAtLeast(0),
                dp(4),
                (edge + dp(2)).roundToInt().coerceAtLeast(dp(4)),
                (stripItems.height - dp(4)).coerceAtLeast(dp(8)),
            )
            stripItems.invalidate()
        }
    }

    private fun clearDockInsertionPreview() {
        if (!::stripItems.isInitialized) return
        dockInsertionMarker?.let(stripItems.overlay::remove)
        dockInsertionMarker = null
        dockInsertionTail?.let(stripItems::removeView)
        dockInsertionTail = null
        dockInsertionPreviewIndex = null
        if (dragItems.size <= dockVisibleSlots) {
            dragItems.forEach { item ->
                val itemParams = item.card.layoutParams as? LinearLayout.LayoutParams ?: return@forEach
                if (itemParams.width != 0 || itemParams.weight != 1f) {
                    itemParams.width = 0
                    itemParams.weight = 1f
                    item.card.layoutParams = itemParams
                }
            }
        }
    }

    fun refreshLauncherFloating() {
        if (!embedded && !selectionMode && windowView != null) refresh()
    }

    fun setLauncherTransferVisible(visible: Boolean) {
        if (embedded || selectionMode || windowView == null) return
        if (visible) {
            if (launcherTransferFlags != null) return
            launcherTransferFlags = params.flags
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            root.visibility = View.INVISIBLE
        } else {
            params.flags = launcherTransferFlags ?: return
            launcherTransferFlags = null
            root.visibility = View.VISIBLE
        }
        runCatching { updateWindowLayout() }
    }

    private fun handlesWorkspaceHold(): Boolean =
        openEmbeddedSelections && callerFileActions.any { it.id == WORKSPACE_EDIT_ACTION }

    private fun handleSelectionLongPress(entry: ResourceEntry, anchor: View): Boolean {
        if (!selectionMode) return false
        if (handlesWorkspaceHold()) return true
        val singleItemActionsAllowed = !selectionSaveMode && !selectionAllowMultiple
        if (singleItemActionsAllowed) {
            val queueTarget = mediaQueueTarget(entry)
            val canQueueMedia = mediaQueueEnabled && queueTarget != null &&
                CompanionViewerDefaults.installedMediaComponent(this) != null
            val canShowCallerActions = !entry.metadata.isDirectory && callerFileActions.isNotEmpty()
            if (canShowCallerActions || canQueueMedia) {
                val actions = buildList<Pair<String, () -> Unit>> {
                    if (canShowCallerActions) callerFileActions.forEach { callerAction ->
                        add(callerAction.label to { selectEntry(entry, callerAction.id) })
                    }
                    if (canQueueMedia) add(
                        (if (requireNotNull(queueTarget).isContainer) "Queue all media in InfiniMedia"
                        else "Queue in InfiniMedia") to {
                        launchEmbeddedAction(requireNotNull(queueTarget).uri, MainActivity.ACTION_OVERLAY_QUEUE_AUDIO)
                    })
                }
                if (embedded) {
                    showEmbeddedActions(actions, anchor, title = entry.metadata.name)
                    return true
                }
                val menu = android.widget.PopupMenu(this, anchor)
                actions.forEachIndexed { index, (label, _) -> menu.menu.add(0, index, index, label) }
                menu.setOnMenuItemClickListener { item ->
                    actions.getOrNull(item.itemId)?.second?.invoke()
                    true
                }
                menu.show()
                return true
            }
        }
        val mimeType = selectionNewFileMimeType
        if (
            !selectionSaveMode &&
                mimeType != null &&
                entry.metadata.isDirectory &&
                !entry.metadata.isSymbolicLink &&
                !entry.metadata.isBrokenLink
        ) {
            val menu = android.widget.PopupMenu(this, anchor)
            menu.menu.add("New")
            menu.setOnMenuItemClickListener {
                completeNewFileSelection(entry)
                true
            }
            menu.show()
            return true
        }
        if (
            selectionAllowMultiple &&
                entry.metadata.isDirectory &&
                selectionRecursiveAudioDirectories
        ) {
            createRecursiveAudioPlaylist(entry)
        } else if (
            selectionAllowMultiple &&
                !entry.metadata.isDirectory &&
                com.infinifolder.storage.LinkResolver.kind(entry.metadata) == null
        ) {
            toggleSelection(entry, anchor)
        }
        return true
    }

    private fun startLauncherDrag(item: DragItem): Boolean {
        if (launcherDrag != null || windowView == null) return true
        var started = false
        try {
            val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val transferToDesktop = LauncherFileDrags.attached &&
                packageManager.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName ==
                    LaunchProgramsBroker.CALLER
            val manager = getSystemService(android.content.pm.ShortcutManager::class.java)
            if (!transferToDesktop && manager?.isRequestPinShortcutSupported != true) {
                Toast.makeText(
                        this,
                        "This launcher does not support pinned shortcuts",
                        Toast.LENGTH_LONG,
                    )
                    .show()
                return true
            }
            val label =
                (item.icon.tag as? ResourceIconResolver.Icon)?.label
                    ?: item.entry.metadata.name.let { name ->
                        if (
                            com.infinifolder.shortcut.ShortcutInfo.isShortcut(
                                name,
                                item.entry.metadata.mimeType,
                            )
                        )
                            name.substringBeforeLast('.')
                        else name
                    }
            // The artwork child excludes the card's transient pressed selector
            // and connection badges, which must not be baked into a launcher icon.
            val artwork = (item.icon as? android.view.ViewGroup)?.getChildAt(0) ?: item.icon
            val shortcut = if (transferToDesktop) null else HomeShortcuts.createFromIcon(this, item.entry, artwork, label)
            val token = if (transferToDesktop) DesktopTransferRequests.registerDrag(item.entry.uri)
                else java.util.UUID.randomUUID().toString()
            val drag = LauncherDrag(token)
            launcherDrag = drag
            val cancellation =
                object : ResultReceiver(Handler(mainLooper)) {
                    override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                        if (resultCode == HomeShortcutDragActivity.ATTACH_OBSERVER) {
                            val observer =
                                androidx.core.os.BundleCompat.getParcelable(
                                    resultData ?: Bundle.EMPTY,
                                    HomeShortcutDragActivity.EXTRA_OBSERVER,
                                    ResultReceiver::class.java,
                                )
                            if (launcherDrag === drag) {
                                drag.observer = observer
                                observer?.send(HomeShortcutDragActivity.DRAG_ACTIVE, Bundle.EMPTY)
                            } else observer?.send(HomeShortcutDragActivity.DRAG_ENDED, Bundle.EMPTY)
                        } else if (launcherDrag === drag) {
                            clearLauncherDrag(cancel = true)
                            dismissWindow()
                        }
                    }
                }
            // The drag carries only a short-lived token. Folder retains the source URI.
            val mime = if (transferToDesktop) DesktopTransferRequests.DRAG_MIME else HomeShortcutDragActivity.MIME_TYPE
            val clip = ClipData(ClipDescription(label, arrayOf(mime)), ClipData.Item(drag.token))
            started =
                item.icon.startDragAndDrop(
                    clip,
                    View.DragShadowBuilder(item.icon),
                    null,
                    View.DRAG_FLAG_GLOBAL,
                )
            if (!started) {
                clearLauncherDrag(cancel = false)
                Toast.makeText(this, "Could not start shortcut drag", Toast.LENGTH_SHORT).show()
                return true
            }
            loadGeneration++
            renderGeneration++
            pendingIcons.clear()
            entryIconRefreshers.clear()
            saveWindowPlacement()
            if (shortcut == null) startActivity(home)
            else startActivities(arrayOf(home, HomeShortcutDragActivity.intent(this, shortcut, drag.token, cancellation)))
            // Keep the source window attached for ACTION_DRAG_ENDED while Home receives the drop.
            root.alpha = 0f
            params.flags =
                params.flags or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            updateWindowLayout()
        } catch (error: Exception) {
            com.infinifolder.storage.DiagnosticLog.record(
                "home.shortcut.drag-failed",
                error = error,
            )
            clearLauncherDrag(cancel = started)
            if (started) dismissWindow()
            Toast.makeText(this, error.message ?: "Cannot drag shortcut", Toast.LENGTH_LONG).show()
        }
        return true
    }

    private fun clearLauncherDrag(cancel: Boolean) {
        val drag = launcherDrag ?: return
        launcherDrag = null
        if (cancel) root.cancelDragAndDrop()
        drag.observer?.send(HomeShortcutDragActivity.DRAG_ENDED, Bundle.EMPTY)
    }

    /** Navigate to a synthetic browser location referenced by a shortcut. */
    private fun navigateBrowserLocation(uri: Uri, name: String): Boolean {
        val target = BrowserLocations.floatingDirectory(uri, runtime.local) ?: return false
        if (runtime.local.owns(target) && !runtime.local.hasAccess()) {
            val message = "This location needs access through InfiniFolder's full browser"
            if (selectionMode) fallbackSelection(message)
            else Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        } else show(target, name)
        return true
    }

    /**
     * Resolve links off the UI thread; SFTP and document providers may perform I/O in resolve().
     */
    private fun activateSelectionLink(entry: ResourceEntry) {
        val generation = if (openEmbeddedSelections) navigationGeneration else loadGeneration
        Thread {
                val resolved =
                    com.infinifolder.storage.LinkResolver.resolve(runtime.provider, entry)
                onMain {
                    val currentGeneration = if (openEmbeddedSelections) navigationGeneration else loadGeneration
                    if (!selectionMode || windowView == null || generation != currentGeneration)
                        return@onMain
                    when (resolved) {
                        is ProviderResult.Success -> {
                            val target = resolved.value
                            val targetName =
                                target.name?.takeIf { it.isNotBlank() } ?: entry.metadata.name
                            val targetEntry = target.entry
                            if (openEmbeddedSelections &&
                                (targetEntry?.metadata?.isDirectory == true || BrowserLocations.find(target.uri) != null)
                            ) {
                                openLinkedUri(entry.uri)
                                return@onMain
                            }
                            if (navigateBrowserLocation(target.uri, targetName)) return@onMain
                            val namedTarget =
                                targetEntry?.let { actual ->
                                    actual.copy(metadata = actual.metadata.copy(name = targetName))
                                }
                            when (SelectionLinkRouting.action(target.uri, targetEntry)) {
                                SelectionLinkRouting.Action.URI_HANDLER -> openLinkedUri(target.uri)
                                SelectionLinkRouting.Action.DIRECTORY ->
                                    show(requireNotNull(namedTarget).uri, targetName)
                                SelectionLinkRouting.Action.ARCHIVE ->
                                    if (selectArchivesAsFiles) selectEntry(SelectionLinkRouting.selectedFile(entry, requireNotNull(namedTarget), embedded && selectLinkDocuments))
                                    else browseArchive(requireNotNull(targetEntry), targetName) {
                                        selectEntry(
                                            SelectionLinkRouting.selectedFile(
                                                entry,
                                                requireNotNull(namedTarget),
                                                embedded && selectLinkDocuments,
                                            )
                                        )
                                    }
                                SelectionLinkRouting.Action.FILE ->
                                    selectEntry(
                                        SelectionLinkRouting.selectedFile(
                                            entry,
                                            requireNotNull(namedTarget),
                                            embedded && selectLinkDocuments,
                                        )
                                    )
                            }
                        }
                        is ProviderResult.Failure ->
                            Toast.makeText(this, resolved.message, Toast.LENGTH_SHORT).show()
                        is ProviderResult.Unsupported ->
                            Toast.makeText(this, "This link cannot be opened", Toast.LENGTH_SHORT)
                                .show()
                    }
                }
            }
            .apply {
                name = "FloatingSelectionLinkResolve"
                priority = Thread.NORM_PRIORITY
            }
            .start()
    }

    private fun openUsbDrive(entry: ResourceEntry) {
        val generation = navigationGeneration
        com.infinifolder.UsbDriveActions.open(this, runtime, entry.uri,
            { windowView != null && generation == navigationGeneration }) { destination ->
            show(destination, entry.metadata.name)
        }
    }

    private fun toggleUsbDrive(entry: ResourceEntry, anchor: View) {
        val generation = navigationGeneration
        com.infinifolder.UsbDriveActions.toggle(this, runtime, entry.uri,
            { windowView != null && generation == navigationGeneration },
            confirm = { unlock ->
                showEmbeddedActions(listOf("Unlock" to unlock, "Cancel" to {}),
                    anchor = anchor, title = "Unlock USB drive for writes?",
                    message = com.infinifolder.UsbDriveActions.unlockWarning)
            }, refreshed = ::refresh)
    }

    private fun activate(entry: ResourceEntry) {
        if (runtime.usbDrives.isDrive(entry.uri)) {
            openUsbDrive(entry)
            return
        }
        if (selectionMode) {
            if (SelectionLinkRouting.selectDocument(entry, embedded && selectLinkDocuments)) {
                selectEntry(entry)
                return
            }
            val location = BrowserLocations.find(entry.uri)
            if (
                current == com.infinifolder.storage.ContainerLinksProvider.ROOT && location != null
            ) {
                when (location.key) {
                    "application_public" -> show(entry.uri, entry.metadata.name)
                    "partial_downloads" ->
                        show(
                            com.infinifolder.storage.PartialDownloadsProvider.ROOT,
                            entry.metadata.name,
                        )
                    "external_link_history" ->
                        show(
                            com.infinifolder.storage.RecentExternalLinksProvider.ROOT,
                            entry.metadata.name,
                        )
                    "installed_apps" ->
                        show(com.infinifolder.apps.AppsUri.ROOT_URI, entry.metadata.name)
                    "saf_locations" -> show(entry.uri, entry.metadata.name)
                    "network" -> show(entry.uri, entry.metadata.name)
                    "virtual-root" ->
                        show(
                            com.infinifolder.storage.ContainerLinksProvider.ROOT,
                            entry.metadata.name,
                        )
                    "internal_shared",
                    "pin_board" -> {
                        if (entry.ref.providerId == "browser-location") {
                            fallbackSelection(
                                "This location needs access through InfiniFolder's full browser"
                            )
                        } else show(entry.uri, entry.metadata.name)
                    }
                    else ->
                        if (entry.metadata.isDirectory) show(entry.uri, entry.metadata.name)
                        else selectEntry(entry)
                }
            } else if (entry.metadata.isDirectory) show(entry.uri, entry.metadata.name)
            else if (!selectArchivesAsFiles && browseArchive(entry) { selectEntry(entry) }) Unit
            else if (com.infinifolder.storage.LinkResolver.kind(entry.metadata) != null) {
                activateSelectionLink(entry)
            } else selectEntry(entry)
            return
        }
        if (navigateBrowserLocation(entry.uri, entry.metadata.name)) return
        when {
            entry.metadata.isDirectory -> show(entry.uri, entry.metadata.name)
            browseArchive(entry) { launchInMain(entry.uri) } -> Unit
            else -> launchInMain(entry.uri)
        }
    }

    /**
     * Opens a supported container in this browser without making callers understand archive URIs.
     */
    private fun browseArchive(
        entry: ResourceEntry,
        displayName: String = entry.metadata.name,
        onUnavailable: () -> Unit,
    ): Boolean {
        if (
            !ArchiveNavigationPolicy.shouldBrowse(
                name = entry.metadata.name,
                mimeType = entry.metadata.mimeType,
                isApplicationUri = com.infinifolder.apps.AppsUri.isAppUri(entry.uri),
            )
        )
            return false

        val generation = loadGeneration
        Thread {
                val destination = try {
                    if (ArchiveUri.isArchiveUri(entry.uri)) {
                        // Nested entries can be stream-only. Cache them before asking
                        // their reader to inspect the container so it can seek locally.
                        val cached = runtime.archives.extractToCache(entry.uri)
                        val mounted = ArchiveUri.toArchiveUri(Uri.fromFile(cached))
                        runtime.archives.getArchiveTree(ArchiveUri.getSourceUri(mounted))
                        mounted
                    } else if (com.infinifolder.ContainerNavigation.verify(runtime, entry)) {
                        ArchiveUri.toArchiveUri(entry.uri)
                    } else null
                } catch (_: Exception) {
                    null
                }
                onMain {
                    if (windowView == null || generation != loadGeneration) return@onMain
                    if (destination != null) show(destination, displayName)
                    else onUnavailable()
                }
            }
            .apply { name = "FolderContainerVerify" }
            .start()
        return true
    }

    private fun addAuthoritativeIconMetadata(bundle: Bundle, entries: List<ResourceEntry>) {
        val descriptors = entries.map(iconResolver::authoritativeDescriptor)
        bundle.putIntArray(FileSelectionContract.EXTRA_ITEM_ICON_AUTHORITIES,
            descriptors.map { it.authority.coerceAtLeast(0) }.toIntArray())
        bundle.putStringArrayList(FileSelectionContract.EXTRA_ITEM_ICON_AUTHORITATIVE_URIS,
            ArrayList(descriptors.map { it.sourceUri?.toString().orEmpty() }))
        bundle.putStringArrayList(FileSelectionContract.EXTRA_ITEM_ICON_REVISIONS,
            ArrayList(descriptors.map { it.sourceRevision }))
        descriptors.firstOrNull()?.let { descriptor ->
            bundle.putInt(FileSelectionContract.EXTRA_RESULT_ICON_AUTHORITY, descriptor.authority.coerceAtLeast(0))
            descriptor.sourceUri?.let { bundle.putString(FileSelectionContract.EXTRA_RESULT_ICON_AUTHORITATIVE_URI, it.toString()) }
            bundle.putString(FileSelectionContract.EXTRA_RESULT_ICON_REVISION, descriptor.sourceRevision)
        }
    }

    private fun selectEntry(entry: ResourceEntry, actionId: String? = null) {
        if (openEmbeddedSelections && actionId == null) {
            openLinkedUri(entry.uri)
            return
        }
        val mime =
            com.infinifolder.mime.MimeRegistry.effective(
                entry.metadata.name,
                entry.metadata.mimeType.ifBlank { "application/octet-stream" },
            )
        if (!matchesSelectionFormat(entry, mime)) {
            val accepted = (selectionMimeTypes + selectionExtensions.map { ".$it" }).distinct()
            Toast.makeText(
                    this,
                    "Choose a supported file${accepted.takeIf { it.isNotEmpty() }?.let { " (${it.joinToString()})" }.orEmpty()}",
                    Toast.LENGTH_SHORT,
                )
                .show()
            return
        }
        if (selectionAllowMultiple) {
            toggleSelection(entry)
            return
        }
        val result =
            Bundle().apply {
                actionId?.let { putString(FileSelectionContract.EXTRA_RESULT_FILE_ACTION, it) }
                putString(FileSelectionContract.EXTRA_RESULT_URI, entry.uri.toString())
                putString(FileSelectionContract.EXTRA_RESULT_NAME, entry.metadata.name)
                putString(FileSelectionContract.EXTRA_RESULT_MIME, mime)
                entry.metadata.sizeBytes?.let {
                    putLong(FileSelectionContract.EXTRA_RESULT_SIZE, it)
                }
                addSelectionLocation(this)
                addAuthoritativeIconMetadata(this, listOf(entry))
            }
        finishSelection(FileSelectionContract.RESULT_SELECTED, result)
        if (embedded) return
        removeWindow()
        closeRequested()
    }

    private fun toggleSelection(entry: ResourceEntry, card: View? = null) {
        val key = entry.uri.toString()
        if (selectedEntries.remove(key) == null) selectedEntries[key] = entry
        card?.alpha = if (key in selectedEntries) 0.58f else 1f
        updateSelectionControls()
    }

    private fun updateSelectionControls() {
        selectionDoneView?.visibility =
            if (selectionMode && (selectionAllowMultiple || selectionSaveMode)) View.VISIBLE
            else View.GONE
        selectionDoneView?.text =
            when {
                selectionDirectoryMode -> "Use this folder"
                selectionSaveMode -> "Save here"
                else -> "Open (${selectedEntries.size})"
            }
        selectionDoneView?.contentDescription =
            if (selectionDirectoryMode) "Select this directory" else if (selectionSaveMode) "Save in this directory" else "Finish selecting files"
        normalActionView?.visibility = if (selectionMode && !openEmbeddedSelections) View.GONE else View.VISIBLE
    }

    private fun completeNewFileSelection(directory: ResourceEntry) {
        val mimeType = selectionNewFileMimeType ?: return
        val result =
            Bundle().apply {
                putBoolean(FileSelectionContract.EXTRA_RESULT_IS_NEW_FILE, true)
                putString(FileSelectionContract.EXTRA_RESULT_DIRECTORY, directory.uri.toString())
                putString(
                    FileSelectionContract.EXTRA_RESULT_DIRECTORY_NAME,
                    directory.metadata.name,
                )
                putString(FileSelectionContract.EXTRA_RESULT_NEW_FILE_MIME_TYPE, mimeType)
                selectionNewFileExtension?.let {
                    putString(FileSelectionContract.EXTRA_RESULT_NEW_FILE_EXTENSION, it)
                }
                if (::scroll.isInitialized)
                    putInt(FileSelectionContract.EXTRA_RESULT_SCROLL_Y, scroll.scrollY)
            }
        finishSelection(FileSelectionContract.RESULT_SELECTED, result)
        if (embedded) return
        removeWindow()
        closeRequested()
    }

    private fun completeSaveSelection() {
        val directory = current
        if (directory == null) {
            Toast.makeText(this, "Choose a directory to save into", Toast.LENGTH_SHORT).show()
            return
        }
        val result =
            Bundle().apply {
                putString(FileSelectionContract.EXTRA_SAVE_DIRECTORY, directory.toString())
                selectionSaveFileName?.let {
                    putString(FileSelectionContract.EXTRA_SAVE_FILE_NAME, it)
                }
            }
        finishSelection(FileSelectionContract.RESULT_SELECTED, result)
        if (embedded) return
        removeWindow()
        closeRequested()
    }

    private fun completeMultipleSelection(
        entries: List<ResourceEntry> = selectedEntries.values.toList(),
        parents: Map<String, SelectionParent> = emptyMap(),
    ) {
        if (entries.isEmpty()) {
            Toast.makeText(this, "Select at least one file", Toast.LENGTH_SHORT).show()
            return
        }
        val result =
            Bundle().apply {
                putStringArrayList(
                    FileSelectionContract.EXTRA_RESULT_URIS,
                    ArrayList(entries.map { it.uri.toString() }),
                )
                putStringArrayList(
                    FileSelectionContract.EXTRA_RESULT_NAMES,
                    ArrayList(entries.map { it.metadata.name }),
                )
                putStringArrayList(
                    FileSelectionContract.EXTRA_RESULT_MIMES,
                    ArrayList(
                        entries.map { it.metadata.mimeType.ifBlank { "application/octet-stream" } }
                    ),
                )
                putLongArray(
                    FileSelectionContract.EXTRA_RESULT_SIZES,
                    entries.map { it.metadata.sizeBytes ?: -1L }.toLongArray(),
                )
                putStringArrayList(
                    FileSelectionContract.EXTRA_ITEM_DIRECTORY_URIS,
                    ArrayList(entries.map { parents[it.uri.toString()]?.uri?.toString().orEmpty() }),
                )
                putStringArrayList(
                    FileSelectionContract.EXTRA_ITEM_DIRECTORY_NAMES,
                    ArrayList(entries.map { parents[it.uri.toString()]?.name.orEmpty() }),
                )
                putStringArrayList(
                    FileSelectionContract.EXTRA_ITEM_DIRECTORY_COVER_URIS,
                    ArrayList(
                        entries.map { parents[it.uri.toString()]?.coverUri?.toString().orEmpty() }
                    ),
                )
                addSelectionLocation(this)
                addAuthoritativeIconMetadata(this, entries)
            }
        selectionScanning = false
        finishSelection(FileSelectionContract.RESULT_SELECTED, result)
        if (embedded) return
        removeWindow()
        closeRequested()
    }

    /** Long-pressing a folder in a multi-select request queues matching media recursively. */
    private fun createRecursiveAudioPlaylist(root: ResourceEntry) {
        if (!selectionMode || !selectionAllowMultiple || !selectionRecursiveAudioDirectories) return
        selectionScanning = true
        reportSelectionProgress(
            FileSelectionContract.RESULT_LOADING_STARTED,
            root.metadata.name,
            0,
            0,
        )
        removeWindow()
        Thread {
                val scanStartedAt = android.os.SystemClock.elapsedRealtime()
                val found = linkedMapOf<String, ResourceEntry>()
                val parents = linkedMapOf<String, SelectionParent>()
                val visited = hashSetOf<com.infinifolder.model.ResourceRef>()
                val queue = ArrayDeque<Pair<ResourceEntry, Int>>()
                queue.add(root to 0)
                var foldersRead = 0
                var foldersFailed = 0
                var truncated = false
                var lastProgressAt = System.currentTimeMillis()
                while (
                    queue.isNotEmpty() &&
                        selectionMode &&
                        selectionScanning &&
                        !Thread.currentThread().isInterrupted
                ) {
                    val (folder, depth) = queue.removeFirst()
                    if (depth > 128 || !visited.add(folder.ref)) {
                        truncated = true
                        continue
                    }
                    if (++foldersRead > 50_000) {
                        truncated = true
                        break
                    }
                    val folderEntries = linkedMapOf<String, ResourceEntry>()
                    var listAttempt = 0
                    var listingComplete = false
                    var listingFailed = false
                    while (
                        selectionScanning &&
                            listAttempt < MAX_SELECTION_LIST_ATTEMPTS &&
                            !Thread.currentThread().isInterrupted
                    ) {
                        listAttempt++
                        try {
                            when (val result = runtime.provider.list(folder.ref)) {
                                is ProviderResult.Success -> {
                                    if (!result.isLoading) {
                                        // A completed result is authoritative; discard any
                                        // stale rows accumulated from earlier partial polls.
                                        folderEntries.clear()
                                        result.value.forEach {
                                            folderEntries[it.uri.toString()] = it
                                        }
                                        listingComplete = true
                                        break
                                    } else {
                                        result.value.forEach {
                                            folderEntries[it.uri.toString()] = it
                                        }
                                    }
                                }
                                is ProviderResult.Failure,
                                is ProviderResult.Unsupported -> {
                                    listingFailed = true
                                    break
                                }
                            }
                        } catch (error: Exception) {
                            listingFailed = true
                            com.infinifolder.storage.DiagnosticLog.record(
                                "infiniselect.audio-folder.list-failed",
                                "folder=${folder.metadata.name}",
                                error,
                            )
                            break
                        }
                        if (listAttempt < MAX_SELECTION_LIST_ATTEMPTS && selectionScanning) {
                            try {
                                Thread.sleep((100L * listAttempt).coerceAtMost(700L))
                            } catch (_: InterruptedException) {
                                Thread.currentThread().interrupt()
                                break
                            }
                        }
                    }
                    if (!listingComplete || listingFailed) foldersFailed++
                    val entries = folderEntries.values.toList()
                    if (entries.isNotEmpty()) {
                        // Keep only a URI to the likely cover image. Do not open or
                        // decode it during the directory scan.
                        val directoryCoverUri =
                            entries
                                .asSequence()
                                .filter {
                                    !it.metadata.isDirectory &&
                                        !it.metadata.isSymbolicLink &&
                                        !it.metadata.isBrokenLink &&
                                        it.metadata.canRead
                                }
                                .filter { it.metadata.name.startsWith("cover.", ignoreCase = true) }
                                .filter {
                                    it.metadata.mimeType.startsWith("image/", ignoreCase = true) ||
                                        com.infinifolder.mime.MimeRegistry.guess(it.metadata.name)
                                            .startsWith("image/", ignoreCase = true)
                                }
                                .sortedWith(
                                    compareBy<ResourceEntry>(
                                        { it.metadata.name.lowercase(java.util.Locale.ROOT) },
                                        { it.metadata.name },
                                    )
                                )
                                .firstOrNull()
                                ?.uri
                        for (entry in entries) {
                            if (found.size >= 50_000) {
                                truncated = true
                                break
                            }
                            if (
                                entry.metadata.isDirectory &&
                                    !entry.metadata.isSymbolicLink &&
                                    !entry.metadata.isBrokenLink
                            ) {
                                queue.add(entry to depth + 1)
                            } else if (
                                !entry.metadata.isDirectory &&
                                    !entry.metadata.isSymbolicLink &&
                                    com.infinifolder.storage.LinkResolver.kind(entry.metadata) ==
                                        null &&
                                    !ArchiveFormats.isPlaylist(
                                        entry.metadata.name,
                                        entry.metadata.mimeType,
                                    )
                            ) {
                                val mime =
                                    com.infinifolder.mime.MimeRegistry.effective(
                                        entry.metadata.name,
                                        entry.metadata.mimeType.ifBlank {
                                            "application/octet-stream"
                                        },
                                    )
                                if (matchesSelectionFormat(entry, mime)) {
                                    val key = entry.uri.toString()
                                    if (found.putIfAbsent(key, entry) == null) {
                                        parents[key] =
                                            SelectionParent(
                                                folder.uri,
                                                folder.metadata.name,
                                                directoryCoverUri,
                                            )
                                    }
                                }
                            }
                        }
                    }
                    if (listingFailed) {
                        com.infinifolder.storage.DiagnosticLog.record(
                            "infiniselect.audio-folder.list-incomplete",
                            "folder=${folder.metadata.name} attempts=$listAttempt entries=${folderEntries.size}",
                        )
                    } else if (!listingComplete) {
                        com.infinifolder.storage.DiagnosticLog.record(
                            "infiniselect.audio-folder.list-still-loading",
                            "folder=${folder.metadata.name} attempts=$listAttempt entries=${folderEntries.size}",
                        )
                    }
                    val now = System.currentTimeMillis()
                    if (foldersRead == 1 || foldersRead % 16 == 0 || now - lastProgressAt >= 500L) {
                        reportSelectionProgress(
                            FileSelectionContract.RESULT_LOADING_PROGRESS,
                            root.metadata.name,
                            foldersRead,
                            found.size,
                        )
                        lastProgressAt = now
                    }
                    if (truncated) break
                }
                onMain {
                    if (!selectionMode || selectionReceiver == null) return@onMain
                    if (found.isEmpty()) {
                        reportSelectionProgress(
                            FileSelectionContract.RESULT_LOADING_FAILED,
                            "No supported media files were found",
                            foldersRead,
                            0,
                        )
                        selectionScanning = false
                        finishSelection(FileSelectionContract.RESULT_CANCELLED, Bundle())
                        removeWindow()
                        closeRequested()
                        return@onMain
                    }
                    if (foldersFailed > 0 || truncated) {
                        val detail =
                            buildList {
                                    if (foldersFailed > 0)
                                        add("$foldersFailed folders could not be fully read")
                                    if (truncated) add("scan limit reached")
                                }
                                .joinToString("; ")
                        reportSelectionProgress(
                            FileSelectionContract.RESULT_LOADING_PROGRESS,
                            "Using ${found.size} files; $detail",
                            foldersRead,
                            found.size,
                        )
                    }
                    completeMultipleSelection(found.values.toList(), parents)
                    val directoryCount =
                        parents.values.asSequence().map { it.uri.toString() }.distinct().count()
                    com.infinifolder.storage.DiagnosticLog.record(
                        "infiniselect.audio-folder.complete",
                        "folders=$foldersRead directories=$directoryCount tracks=${found.size} partialFolders=$foldersFailed truncated=$truncated elapsedMs=${android.os.SystemClock.elapsedRealtime() - scanStartedAt}",
                    )
                }
            }
            .apply {
                name = "InfiniSelectAudioFolderScan"
                priority = Thread.NORM_PRIORITY
            }
            .start()
    }

    private fun reportSelectionProgress(code: Int, label: String, folders: Int, tracks: Int) {
        selectionReceiver?.send(
            code,
            Bundle().apply {
                putString(FileSelectionContract.EXTRA_PROGRESS_LABEL, label)
                putInt(FileSelectionContract.EXTRA_PROGRESS_FOLDERS, folders)
                putInt(FileSelectionContract.EXTRA_PROGRESS_TRACKS, tracks)
            },
        )
    }

    private fun matchesMime(pattern: String, mime: String): Boolean {
        val p = pattern.trim().lowercase()
        val m = mime.trim().lowercase()
        return p == "*/*" ||
            p == m ||
            (p.endsWith("/*") && m.startsWith(p.substringBefore('/') + "/"))
    }

    private fun addSelectionLocation(result: Bundle) {
        current?.let {
            result.putString(FileSelectionContract.EXTRA_RESULT_DIRECTORY, it.toString())
        }
        if (::scroll.isInitialized)
            result.putInt(FileSelectionContract.EXTRA_RESULT_SCROLL_Y, scroll.scrollY)
    }

    private fun cancelSelection() {
        if (!selectionMode) return
        finishSelection(
            FileSelectionContract.RESULT_CANCELLED,
            Bundle().apply { addSelectionLocation(this) },
        )
    }

    private fun restoreSelectionScrollPosition() {
        val target = selectionRestoreScrollY ?: return
        if (!selectionMode) return
        scroll.post {
            scroll.viewTreeObserver.addOnGlobalLayoutListener(
                object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
                    override fun onGlobalLayout() {
                        if (!scroll.isAttachedToWindow || scroll.height == 0) return
                        scroll.viewTreeObserver.removeOnGlobalLayoutListener(this)
                        scroll.scrollTo(0, target)
                        selectionRestoreScrollY = null
                    }
                }
            )
        }
    }

    /**
     * Directories and real containers remain visible so a filtered picker can browse inside them.
     */
    private fun isVisibleInFilteredSelection(entry: ResourceEntry): Boolean {
        if (entry.metadata.isDirectory) return true
        val mime =
            com.infinifolder.mime.MimeRegistry.effective(
                entry.metadata.name,
                entry.metadata.mimeType.ifBlank { "application/octet-stream" },
            )
        return isBrowsableSelectionContainer(entry) || matchesSelectionFormat(entry, mime)
    }

    private fun isBrowsableSelectionContainer(entry: ResourceEntry): Boolean =
        ArchiveNavigationPolicy.shouldBrowse(
            name = entry.metadata.name,
            mimeType = entry.metadata.mimeType,
            isApplicationUri = com.infinifolder.apps.AppsUri.isAppUri(entry.uri),
        )

    private fun matchesSelectionFormat(entry: ResourceEntry, mime: String): Boolean {
        val hasMimeFilter = selectionMimeTypes.any { it.isNotBlank() && it != "*/*" }
        val hasExtensionFilter = selectionExtensions.isNotEmpty()
        if (!hasMimeFilter && !hasExtensionFilter) return true
        val mimeMatch =
            selectionMimeTypes.any {
                it.isNotBlank() && (it != "*/*" || !hasExtensionFilter) && matchesMime(it, mime)
            }
        val name = entry.metadata.name.substringAfterLast('/').lowercase(java.util.Locale.ROOT)
        val extensionMatch =
            selectionExtensions.any { extension ->
                val normalized = extension.trim().removePrefix(".").lowercase(java.util.Locale.ROOT)
                normalized.isNotEmpty() && (name == normalized || name.endsWith(".$normalized"))
            }
        return mimeMatch || extensionMatch
    }

    private fun finishSelection(code: Int, data: Bundle) {
        val receiver = selectionReceiver ?: return
        if (embedded && code == FileSelectionContract.RESULT_SELECTED) {
            receiver.send(code, data)
            return
        }
        selectionReceiver = null
        selectionScanning = false
        selectionScanning = false
        selectionMode = false
        selectionAllowMultiple = false
        selectionSaveMode = false
        selectionDirectoryMode = false
        selectionSaveFileName = null
        selectionNewFileMimeType = null
        selectionNewFileExtension = null
        selectionRecursiveAudioDirectories = false
        selectionMimeTypes = emptyList()
        selectionExtensions = emptyList()
        hideUnsupportedSelectionFiles = false
        selectionRestoreScrollY = null
        selectedEntries.clear()
        receiver.send(code, data)
    }

    private fun fallbackSelection(message: String) {
        finishSelection(
            FileSelectionContract.RESULT_FALLBACK,
            Bundle().apply {
                putBoolean(FileSelectionContract.EXTRA_FALLBACK_TO_SOURCES, true)
                putString(FileSelectionContract.EXTRA_FAILURE_MESSAGE, message)
            },
        )
        removeWindow()
        closeRequested()
    }

    private fun openLinkedUri(uri: Uri) {
        if (openEmbeddedSelections) {
            relayEmbeddedOpen(uri, edit = false)
            return
        }
        try {
            // Reuse Folder's dispatcher for web, apps, commands and arbitrary registered URIs.
            startActivity(
                HomeItemActivity.intent(this, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (error: Exception) {
            com.infinifolder.storage.DiagnosticLog.record(
                "selector.link.dispatch-failed",
                error = error,
            )
            Toast.makeText(
                    this,
                    error.message ?: "No application can open this link",
                    Toast.LENGTH_LONG,
                )
                .show()
        }
    }

    private fun showCurrentFolderSearch() {
        val location = current ?: return
        if (runtime.provider.refForUri(location) == null) {
            Toast.makeText(this, "This location cannot be searched", Toast.LENGTH_SHORT).show()
            return
        }
        StorageSearchDialog.show(
            context = this,
            runtime = runtime,
            rootUri = location,
            iconResolver = iconResolver,
            overlayWindow = !embedded,
            embeddedHost = root.takeIf { embedded },
            launcherDragSurface = launcherSurface().takeIf {
                LauncherFileDrags.attached && (!embedded || openEmbeddedSelections)
            },
            onSearchVisibilityChanged = ::setSearchDialogVisible,
            onOpen = { hit ->
                val entry = hit.entry
                when {
                    selectionMode -> selectEntry(entry)
                    entry.metadata.isDirectory -> show(entry.uri, entry.metadata.name)
                    browseArchive(entry) { launchInMain(entry.uri) } -> Unit
                    else -> launchInMain(entry.uri)
                }
            },
            onMove = { hit -> requestSearchMove(hit) },
            onResults = { resultsUri, resultsName -> show(resultsUri, resultsName) },
        )
    }

    private fun requestSearchMove(hit: com.infinifolder.StorageSearchHit) {
        val token = DesktopTransferRequests.register(DesktopTransferRequests.Request(
            source = hit.entry.uri, workspace = hit.parentUri, destination = null,
            move = true, changed = null,
        ))
        val request = Intent(this, com.infinifolder.DesktopTransferActivity::class.java)
            .setAction(DesktopTransferRequests.ACTION)
            .putExtra(DesktopTransferRequests.TOKEN, token)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { startActivity(request) }
            .onFailure { error ->
                Toast.makeText(this, error.message ?: "Could not start moving this item", Toast.LENGTH_LONG).show()
            }
    }

    private fun relayEmbeddedOpen(uri: Uri, edit: Boolean) {
        finishSelection(
            FileSelectionContract.RESULT_SELECTED,
            Bundle().apply {
                putString(FileSelectionContract.EXTRA_RESULT_URI, uri.toString())
                putString(FileSelectionContract.EXTRA_RESULT_NAME, uri.lastPathSegment.orEmpty())
                putString(
                    FileSelectionContract.EXTRA_RESULT_MIME,
                    if (edit) LaunchProgramsBroker.EDIT_DIRECTORY else "application/octet-stream",
                )
            },
        )
    }

    private fun launchInMain(uri: Uri, inApp: Boolean = false) {
        if (openEmbeddedSelections) {
            relayEmbeddedOpen(uri, edit = inApp)
            return
        }
        val launch = if (inApp) MainActivity.directoryIntent(this, uri)
            else HomeItemActivity.launcherIntent(this, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(launch)
        dismissWindow()
    }

    private fun loadVisibleIcons() {
        if (pendingIcons.isEmpty() || visibleIconsScheduled) return
        visibleIconsScheduled = true
        scroll.postOnAnimation {
            scroll.post {
                visibleIconsScheduled = false
                if (windowView != null) {
                    val visible = android.graphics.Rect()
                    val jobs = pendingIcons.filter { it.first.getGlobalVisibleRect(visible) }
                    pendingIcons.removeAll(jobs.toSet())
                    jobs.forEach { it.second() }
                }
            }
        }
    }

    private fun dismissWindow() {
        if (selectionScanning) return
        // Going to Home deliberately changes focus during a shortcut drag. Its
        // activity/native drag callbacks handle cancellation and final dismissal.
        if (windowView == null || launcherDrag != null) return
        cancelSelection()
        removeWindow()
        closeRequested()
    }

    private fun removeWindow() {
        val view = windowView ?: return
        unregisterCrossWindowBlurListener()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            setWindowBackgroundBlurRadius?.invoke(0)
        }
        unregisterFloatingBackCallback()
        if (!embedded) saveWindowPlacement()
        // Invalidate work before detaching: removal can deliver focus callbacks.
        windowView = null
        LauncherFileDrags.remove(this)
        launcherTransferFlags = null
        stopObservingLauncherDirectory()
        launcherTouchActive = false
        launcherTransferActive = false
        deferredListing = null
        navigationGeneration++
        loadGeneration++
        renderGeneration++
        pendingIcons.clear()
        entryIconRefreshers.clear()
        dragItems.clear()
        view.visibility = View.GONE
        runCatching { detachView(view) }
            .onFailure {
                com.infinifolder.storage.DiagnosticLog.record("floating.dismiss.failed", error = it)
            }
    }

    fun destroy() {
        cancelSelection()
        if (systemDialogsRegistered) {
            unregisterReceiver(systemDialogs)
            systemDialogsRegistered = false
        }
        clearLauncherDrag(cancel = true)
        removeWindow()
        registrySubscription?.close()
        presentationSubscription?.close()
        getSharedPreferences("browser", MODE_PRIVATE)
            .unregisterOnSharedPreferenceChangeListener(iconPreferencesListener)
        if (iconResolverDelegate.isInitialized()) iconResolver.close()
    }

    /** Opaque to the gateway: only Folder interprets and validates this browser state. */
    fun workspacePreview(directory: Uri): Bitmap? {
        val view = windowView ?: return null
        if (!handlesWorkspaceHold() || current != directory || view.width <= 0 || view.height <= 0) return null
        val scale = minOf(1f, 384f / maxOf(view.width, view.height))
        val width = (view.width * scale).roundToInt().coerceAtLeast(1)
        val height = (view.height * scale).roundToInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        return try {
            view.draw(Canvas(bitmap).apply {
                scale(width.toFloat() / view.width, height.toFloat() / view.height)
            })
            bitmap
        } catch (_: RuntimeException) {
            bitmap.recycle()
            null
        }
    }

    fun saveEmbeddedState(): Bundle =
        Bundle().apply {
            val start = selectionStartUri ?: return@apply
            putString(
                "route",
                SelectionBreadcrumbState.encode(
                    start,
                    trail.map { SelectionBreadcrumb(it.uri.toString(), it.name) },
                    selectionRootUri().toString(),
                ),
            )
            if (::scroll.isInitialized) putInt("scroll", scroll.scrollY)
            if (horizontalStrip && ::strip.isInitialized) putInt("scrollX", strip.scrollX)
        }

    fun resize(width: Int, height: Int) {
        embeddedWidth = width.coerceAtLeast(1)
        embeddedHeight = height.coerceAtLeast(1)
        if (::params.isInitialized) {
            params.width = embeddedWidth
            params.height = embeddedHeight
            if (listingReady) render(currentEntries)
        }
    }

    fun goBack(): Boolean {
        if (trail.size <= 1) return false
        val parent = trail[trail.lastIndex - 1]
        show(parent.uri, parent.name)
        return true
    }

    private fun applyListingWhenIdle(action: () -> Unit) {
        if (launcherTouchActive) {
            deferredListing = action
        } else {
            deferredListing = null
            action()
        }
    }

    @Suppress("DEPRECATION") // This controller is shared with older floating clients.
    private fun observeLauncherDirectory(uri: Uri) {
        if (!openEmbeddedSelections || launcherObservedDirectory == uri) return
        stopObservingLauncherDirectory()
        val local = runtime.local
        if (local.refForUri(uri) == null) return
        val directory = runCatching { local.fileFor(uri) }.getOrNull() ?: return
        val launchRoot = local.store.root.toPath().resolve("infini/launch")
        if (!directory.toPath().startsWith(launchRoot) || !directory.isDirectory) return
        val replaced = FileObserver.DELETE_SELF or FileObserver.MOVE_SELF
        val events = FileObserver.CREATE or FileObserver.MOVED_TO or FileObserver.DELETE or
            FileObserver.MOVED_FROM or FileObserver.CLOSE_WRITE or replaced
        launcherObservedDirectory = uri
        launcherObserver = object : FileObserver(directory.path, events) {
            override fun onEvent(event: Int, path: String?) {
                if (path?.startsWith(".") == true && path != ".folder.xml") return
                launcherRefreshHandler.post {
                    if (launcherObserver !== this || windowView == null) return@post
                    if (event and replaced != 0) stopObservingLauncherDirectory()
                    launcherRefreshHandler.removeCallbacks(refreshLauncherDirectory)
                    launcherRefreshHandler.postDelayed(refreshLauncherDirectory, 200)
                }
            }
        }.also { it.startWatching() }
    }

    private fun stopObservingLauncherDirectory() {
        launcherObserver?.stopWatching()
        launcherObserver = null
        launcherObservedDirectory = null
        launcherRefreshHandler.removeCallbacks(refreshLauncherDirectory)
    }

    fun refresh() {
        current?.let { show(it, currentDisplayName) }
    }

    /** Lets the floating host dismiss on outside taps and app switches, preserving transient UI. */
    fun dismissFromHost() {
        if (embedded || searchDialogVisible || launcherTransferActive || launcherDrag != null ||
            SystemClock.uptimeMillis() < suppressHostDismissUntil) return
        dismissWindow()
    }

    fun setSearchDialogVisible(visible: Boolean) {
        if (searchDialogVisible == visible) return
        searchDialogVisible = visible
        if (!visible) suppressHostDismissUntil = SystemClock.uptimeMillis() + 600L
    }

    fun configure(
        breadcrumbs: Boolean,
        modified: Boolean,
        links: Boolean,
        actions: List<io.github.gretchycat.infiniselect.SelectionAction>,
        archivesAsFiles: Boolean = false,
        mediaQueue: Boolean = true,
    ) {
        breadcrumbsEnabled = breadcrumbs
        sortByModified = modified
        selectLinkDocuments = links
        selectArchivesAsFiles = archivesAsFiles
        mediaQueueEnabled = mediaQueue
        callerFileActions = actions
        applyToolbarVisibility()
        if (listingReady) render(currentEntries)
    }

    private fun applyToolbarVisibility() {
        val horizontal = horizontalStrip
        val defaults = BrowserDefaults.windowStyle(this)
        val presentation = directoryPresentation
        val alphaPercent = presentation?.backgroundAlpha?.let { (it * 100f / 255f).roundToInt() }
            ?: embeddedBackgroundAlpha?.let { (it * 100f / 255f).roundToInt() }
            ?: if (openEmbeddedSelections) (LAUNCH_BACKGROUND_ALPHA * 100f / 255f).roundToInt()
            else defaults.backgroundAlpha
        val baseBackground = presentation?.backgroundColor ?: embeddedBackgroundColor
            ?: defaults.backgroundColor ?: ThemeManager.activeTheme.background
        val alpha = (alphaPercent.coerceIn(0, 100) * 255 / 100)
        val background = (baseBackground and 0x00FFFFFF) or (alpha shl 24)
        if (embedded) root.setBackgroundColor(background)
        else windowSurface.setBackgroundColor(background)
        // The launcher toolbar shares the pane tint. Stacking two translucent
        // backgrounds would darken the toolbar beyond the requested opacity.
        toolbar?.background?.mutate()?.alpha = if (openEmbeddedSelections) 0 else alpha

        val borderAlpha = presentation?.borderAlpha ?: (defaults.borderAlpha * 255 / 100)
        val borderColor = presentation?.borderColor ?: defaults.borderColor
        val borderWidth = presentation?.borderWidthDp ?: defaults.borderWidthDp
        root.foreground = if (borderWidth > 0f && borderAlpha > 0) {
            android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                cornerRadius = (6f * resources.displayMetrics.density).roundToInt().toFloat()
                setStroke((borderWidth * resources.displayMetrics.density).roundToInt().coerceAtLeast(1),
                    (borderColor and 0x00FFFFFF) or (borderAlpha shl 24))
            }
        } else null
        toolbar?.visibility = if (!horizontal && viewModeToggle != null) View.VISIBLE else View.GONE
        if (::strip.isInitialized) {
            strip.visibility = if (horizontal) View.VISIBLE else View.GONE
            stripItems.layoutTransition = if (horizontal && stripAnimateMoves) {
                LayoutTransition().apply {
                    setDuration(220L)
                    setAnimateParentHierarchy(false)
                    enableTransitionType(LayoutTransition.CHANGING)
                }
            } else null
        }
        if (::scroll.isInitialized) scroll.visibility = if (horizontal) View.GONE else View.VISIBLE
        containerIcon.visibility = if (breadcrumbsEnabled) View.VISIBLE else View.GONE
        breadcrumbScroll.visibility = if (breadcrumbsEnabled) View.VISIBLE else View.GONE
        viewModeToggle?.visibility = View.VISIBLE
        normalActionView?.visibility = if (breadcrumbsEnabled) View.VISIBLE else View.GONE
    }

    private fun showEmbeddedActions(
        actions: List<Pair<String, () -> Unit>>,
        anchor: View? = null,
        title: String? = null,
        message: String? = null,
        anchorRect: android.graphics.Rect? = null,
    ) {
        if (actions.isEmpty() && title == null && message == null) return
        // Keep the original file's anchor if a queued listing refresh replaces its card.
        val requestedAnchorBounds = anchorRect ?: com.infinifolder.BrowserViewCoordinates.boundsIn(root, anchor)
        root.findViewWithTag<View>("embedded-actions")?.let(root::removeView)
        val edge = dp(8)
        fun activeSurfaceWidth(): Int = root.width.takeIf { it > 0 }
            ?: embeddedWidth.takeIf { embedded && it > 1 }
            ?: resources.displayMetrics.widthPixels.coerceAtLeast(1)
        fun activeSurfaceHeight(): Int = root.height.takeIf { it > 0 }
            ?: embeddedHeight.takeIf { embedded && it > 1 }
            ?: if (::params.isInitialized) params.height.takeIf { it > 0 }
                ?: resources.displayMetrics.heightPixels.coerceAtLeast(1)
            else resources.displayMetrics.heightPixels.coerceAtLeast(1)

        val surfaceWidth = activeSurfaceWidth()
        val surfaceHeight = activeSurfaceHeight()
        val maxPopupWidth = (surfaceWidth - edge * 2).coerceAtLeast(1)
        val panelContentWidth = (maxPopupWidth - dp(12)).coerceAtLeast(1)
        val rowHorizontalPadding = dp(14).coerceAtMost(((panelContentWidth - 1) / 2).coerceAtLeast(0))
        val maxTextWidth = (panelContentWidth - rowHorizontalPadding * 2).coerceAtLeast(1)
        val titleHorizontalPadding = dp(12).coerceAtMost(((panelContentWidth - 1) / 2).coerceAtLeast(0))
        val theme = ThemeManager.activeTheme
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = GradientDrawable().apply {
                setColor(theme.background)
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), theme.toolbarText and 0x44FFFFFF)
            }
            elevation = 16 * resources.displayMetrics.density
            isClickable = true
        }
        title?.let { label ->
            panel.addView(TextView(this).apply {
                text = label
                textSize = 16f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(theme.textPrimary)
                maxWidth = maxTextWidth
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(titleHorizontalPadding, dp(9), titleHorizontalPadding, dp(5))
            })
        }
        message?.let { detail ->
            panel.addView(TextView(this).apply {
                text = detail
                textSize = 14f
                setTextColor(theme.textPrimary)
                maxWidth = maxTextWidth
                setPadding(titleHorizontalPadding, dp(2), titleHorizontalPadding, dp(9))
            })
        }
        fun dismissMenu() {
            root.findViewWithTag<View>("embedded-actions")?.let(root::removeView)
        }
        actions.forEach { (label, action) ->
            panel.addView(TextView(this).apply {
                text = label
                textSize = 16f
                setTextColor(theme.textPrimary)
                maxWidth = maxTextWidth
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                gravity = Gravity.CENTER_VERTICAL
                setPadding(rowHorizontalPadding, dp(11), rowHorizontalPadding, dp(11))
                isClickable = true
                isFocusable = true
                setBackgroundResource(android.R.drawable.list_selector_background)
                setOnClickListener {
                    dismissMenu()
                    action()
                }
            })
        }

        val shade = FrameLayout(this).apply {
            tag = "embedded-actions"
            isClickable = true
            setOnClickListener { root.removeView(this) }
        }
        val scroll = object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val widthLimit = (root.width.takeIf { it > 0 } ?: surfaceWidth)
                    .minus(edge * 2).coerceAtLeast(1)
                val heightLimit = (root.height.takeIf { it > 0 } ?: surfaceHeight)
                    .minus(edge * 2).coerceAtLeast(1)
                val parentWidthLimit = if (View.MeasureSpec.getMode(widthMeasureSpec) == View.MeasureSpec.UNSPECIFIED)
                    widthLimit else minOf(widthLimit, View.MeasureSpec.getSize(widthMeasureSpec))
                val parentHeightLimit = if (View.MeasureSpec.getMode(heightMeasureSpec) == View.MeasureSpec.UNSPECIFIED)
                    heightLimit else minOf(heightLimit, View.MeasureSpec.getSize(heightMeasureSpec))
                super.onMeasure(
                    View.MeasureSpec.makeMeasureSpec(parentWidthLimit, View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(parentHeightLimit, View.MeasureSpec.AT_MOST),
                )
            }
        }.apply {
            isFillViewport = false
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = false
            addView(panel)
        }
        shade.addView(scroll, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.LEFT,
        ))
        root.addView(shade, FrameLayout.LayoutParams(-1, -1))
        scroll.post {
            if (scroll.parent !== shade) return@post
            val width = root.width.takeIf { it > 0 } ?: surfaceWidth
            val height = root.height.takeIf { it > 0 } ?: surfaceHeight
            val menuWidth = scroll.width.coerceAtMost((width - edge * 2).coerceAtLeast(1))
            val menuHeight = scroll.height.coerceAtMost((height - edge * 2).coerceAtLeast(1))
            val anchorBounds = requestedAnchorBounds
            val left = anchorBounds?.left ?: (width - menuWidth) / 2
            val below = anchorBounds?.let { it.bottom + dp(4) } ?: (height - menuHeight) / 2
            val above = anchorBounds?.let { it.top - menuHeight - dp(4) } ?: below
            val xInset = minOf(edge, (width - menuWidth).coerceAtLeast(0) / 2)
            val yInset = minOf(edge, (height - menuHeight).coerceAtLeast(0) / 2)
            val x = left.coerceIn(xInset, (width - menuWidth - xInset).coerceAtLeast(xInset))
            val y = (if (below + menuHeight <= height - yInset) below else above)
                .coerceIn(yInset, (height - menuHeight - yInset).coerceAtLeast(yInset))
            val positioned = scroll.layoutParams as FrameLayout.LayoutParams
            positioned.leftMargin = x
            positioned.topMargin = y
            scroll.layoutParams = positioned
        }
    }

    private fun confirmEmbeddedRemove(entry: ResourceEntry, anchor: View?) {
        val isDirectory = entry.metadata.isDirectory && !entry.metadata.isSymbolicLink
        val isLink = com.infinifolder.storage.LinkResolver.kind(entry.metadata) != null
        val title = when {
            isLink -> "Remove link ${entry.metadata.name}?"
            isDirectory -> "Remove folder and its contents?"
            else -> "Remove ${entry.metadata.name}?"
        }
        val message = when {
            isDirectory -> "This will recursively delete '${entry.metadata.name}' and all files and folders inside it. This cannot be undone."
            isLink -> "Only this link is removed. Its target stays untouched."
            else -> "This cannot be undone."
        }
        showEmbeddedActions(
            listOf(
                (if (isLink) "Remove link" else if (isDirectory) "Remove all" else "Remove") to {
                    removeEmbeddedEntry(entry)
                },
                "Cancel" to {},
            ),
            anchor = anchor,
            title = title,
            message = message,
        )
    }

    private fun removeEmbeddedEntry(entry: ResourceEntry) {
        showEmbeddedActions(emptyList(), title = "Removing ${entry.metadata.name}…")
        Thread({
            val result = runCatching {
                FileOperations.batchDelete(
                    entries = listOf(entry),
                    provider = runtime.provider,
                    update = {},
                    isCancelled = { false },
                )
            }
            onMain {
                if (windowView == null) return@onMain
                result.onSuccess {
                    refresh()
                    if (openEmbeddedSelections) LauncherFileDrags.notifyHomeChanged()
                    Toast.makeText(this, "Removed ${entry.metadata.name}", Toast.LENGTH_SHORT).show()
                }.onFailure { error ->
                    root.findViewWithTag<View>("embedded-actions")?.let(root::removeView)
                    Toast.makeText(this, error.message ?: "Could not remove ${entry.metadata.name}", Toast.LENGTH_LONG).show()
                }
            }
        }, "infinifolder-embedded-remove").start()
    }

    private fun mediaQueueTarget(entry: ResourceEntry): MediaQueueTarget? {
        if (AppsUri.isAppUri(entry.uri)) return null
        if (entry.metadata.isDirectory) return MediaQueueTarget(entry.uri, isContainer = true)
        if (ArchiveUri.isArchiveUri(entry.uri) ||
            ArchiveFormats.isDefaultBrowsableArchive(entry.metadata.name, entry.metadata.mimeType)
        ) return MediaQueueTarget(entry.uri, isContainer = true)
        if (MediaTypeDetector.detect(entry.metadata.name, entry.metadata.mimeType) == MediaType.AUDIO) {
            return MediaQueueTarget(entry.uri, isContainer = false)
        }
        if (!ShortcutInfo.isShortcut(entry.metadata.name, entry.metadata.mimeType)) return null
        val shortcut = runCatching { iconResolver.shortcutInfo(entry) }.getOrNull() ?: return null
        val target = runCatching { Uri.parse(shortcut.targetUri) }.getOrNull() ?: return null
        if (AppsUri.isAppUri(target)) return null
        val targetName = target.lastPathSegment?.takeIf(String::isNotBlank)
            ?: shortcut.targetPath?.substringAfterLast('/') ?: entry.metadata.name
        val targetMime = shortcut.targetMimeType ?: runCatching { contentResolver.getType(target) }.getOrNull()
        if (shortcut.targetIsDirectory || ArchiveUri.isArchiveUri(target) ||
            ArchiveFormats.isDefaultBrowsableArchive(targetName, targetMime.orEmpty())
        ) return MediaQueueTarget(target, isContainer = true)
        if (MediaTypeDetector.detect(targetName, targetMime) == MediaType.AUDIO) {
            return MediaQueueTarget(target, isContainer = false)
        }
        val targetEntry = runCatching {
            runtime.provider.refForUri(target)?.let { ref ->
                (runtime.provider.stat(ref) as? ProviderResult.Success)?.value
            }
        }.getOrNull() ?: return null
        return when {
            targetEntry.metadata.isDirectory -> MediaQueueTarget(target, isContainer = true)
            ArchiveFormats.isDefaultBrowsableArchive(targetEntry.metadata.name, targetEntry.metadata.mimeType) ->
                MediaQueueTarget(target, isContainer = true)
            MediaTypeDetector.detect(targetEntry.metadata.name, targetEntry.metadata.mimeType) == MediaType.AUDIO ->
                MediaQueueTarget(target, isContainer = false)
            else -> null
        }
    }

    /** A held launcher item opens management actions; moving still starts a drag. */
    private fun showLauncherEntryActions(entry: ResourceEntry, anchor: View? = null) {
        val menuGeneration = navigationGeneration
        val menuDirectory = current
        val menuBounds = com.infinifolder.BrowserViewCoordinates.boundsIn(root, anchor)
        Thread({
            val shortcut = if (ShortcutInfo.isShortcut(entry.metadata.name, entry.metadata.mimeType))
                runCatching { iconResolver.shortcutInfo(entry) }.getOrNull() else null
            val shortcutTarget = shortcut?.targetUri?.let { runCatching { Uri.parse(it) }.getOrNull() }
            val targetUri = if (AppsUri.isAppUri(entry.uri)) entry.uri else
                shortcutTarget?.takeIf { AppsUri.isAppUri(it) }
            val queueTarget = mediaQueueTarget(entry)
            val canQueueMedia = mediaQueueEnabled && queueTarget != null &&
                CompanionViewerDefaults.installedMediaComponent(this) != null
            val canOpenLinkFileInScribe = !entry.metadata.isSymbolicLink &&
                ShortcutInfo.isShortcut(entry.metadata.name, entry.metadata.mimeType) && entry.metadata.canRead &&
                CompanionViewerDefaults.installedScribeComponent(this) != null
            val actions = buildList<Pair<String, () -> Unit>> {
                add("Add to home screen" to {
                    if (!LauncherFileDrags.addToHome(entry.uri)) {
                        launchEmbeddedAction(entry.uri, MainActivity.ACTION_OVERLAY_ADD_TO_HOME)
                    }
                })
                if (canQueueMedia) add(
                    (if (requireNotNull(queueTarget).isContainer) "Queue all media in InfiniMedia"
                    else "Queue in InfiniMedia") to {
                    launchEmbeddedAction(requireNotNull(queueTarget).uri, MainActivity.ACTION_OVERLAY_QUEUE_AUDIO)
                })
                if (canOpenLinkFileInScribe) add("Open link file in InfiniScribe" to {
                    launchEmbeddedAction(entry.uri, MainActivity.ACTION_OVERLAY_OPEN_LINK_IN_SCRIBE)
                })
                if (embedded && openEmbeddedSelections) callerFileActions.forEach { callerAction ->
                    add(callerAction.label to { selectEntry(entry, callerAction.id) })
                }
                if (!AppsUri.isAppUri(entry.uri)) {
                    add("Change icon" to {
                        launchEmbeddedAction(entry.uri, MainActivity.ACTION_OVERLAY_CHANGE_ICON)
                    })
                    // Keep confirmation and completion in the originating browser surface.
                    add("Remove" to {
                        confirmEmbeddedRemove(entry, anchor)
                    })
                }
                if (targetUri != null) {
                    add("Program info" to {
                        launchEmbeddedAction(targetUri, MainActivity.ACTION_OVERLAY_SHOW_APP_INFO)
                    })
                    add("Properties" to {
                        launchEmbeddedAction(entry.uri, MainActivity.ACTION_OVERLAY_SHOW_PROPERTIES)
                    })
                    val packageName = AppsUri.getPackageName(targetUri)
                    val installed = packageName?.let {
                        runCatching { packageManager.getApplicationInfo(it, 0) }.isSuccess
                    } == true
                    if (installed) add("Uninstall" to {
                        val appPackage = requireNotNull(packageName)
                        runCatching {
                            this@FolderBrowserController.startActivity(Intent(Intent.ACTION_DELETE, Uri.fromParts("package", appPackage, null))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }.onFailure { error -> onMain {
                            Toast.makeText(this@FolderBrowserController, error.message ?: "Could not request uninstall", Toast.LENGTH_LONG).show()
                        } }
                    })
                }
            }
            onMain {
                if (windowView != null && root.isAttachedToWindow && actions.isNotEmpty() &&
                    navigationGeneration == menuGeneration && current == menuDirectory) {
                    showEmbeddedActions(actions, title = entry.metadata.name, anchorRect = menuBounds)
                }
            }
        }, "infinifolder-long-press-actions").start()
    }

    private fun launchEmbeddedAction(uri: Uri, action: String) {
        runCatching {
            startActivity(Intent(this, EmbeddedActionActivity::class.java).apply {
                this.action = action
                data = uri
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        }.onFailure { error ->
            onMain { Toast.makeText(this, error.message ?: "Could not open item action", Toast.LENGTH_LONG).show() }
        }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    private fun onMain(action: () -> Unit) {
        android.os.Handler(mainLooper).post(action)
    }

    companion object {
        private const val TOOLBAR_HEIGHT_DP = 39
        private const val FLOATING_BLUR_RADIUS_DP = 28
        private const val MAX_SELECTION_LIST_ATTEMPTS = 8
        const val EXTRA_URI = "com.infinifolder.overlay.URI"
        const val EXTRA_DISPLAY_NAME = "com.infinifolder.overlay.DISPLAY_NAME"
        const val EXTRA_SELECTION_MODE = "com.infinifolder.overlay.SELECTION_MODE"
        const val EXTRA_SELECTION_SAVE_MODE = "com.infinifolder.overlay.SELECTION_SAVE_MODE"
        const val EXTRA_ALLOW_MULTIPLE = "com.infinifolder.overlay.ALLOW_MULTIPLE"
        const val EXTRA_ALLOW_RECURSIVE_AUDIO_DIRECTORIES =
            "com.infinifolder.overlay.ALLOW_RECURSIVE_AUDIO_DIRECTORIES"
        const val EXTRA_SELECTION_RECEIVER = "com.infinifolder.overlay.SELECTION_RECEIVER"
        const val EXTRA_SELECTION_MIME_TYPES = "com.infinifolder.overlay.SELECTION_MIME_TYPES"
        const val EXTRA_SELECTION_EXTENSIONS = "com.infinifolder.overlay.SELECTION_EXTENSIONS"
        const val EXTRA_HIDE_UNSUPPORTED = "com.infinifolder.overlay.HIDE_UNSUPPORTED"
        const val EXTRA_SELECTION_SCROLL_Y = "com.infinifolder.overlay.SELECTION_SCROLL_Y"

        fun intent(context: android.content.Context, uri: Uri) =
            Intent(context, FloatingContainerService::class.java).setData(uri)

        fun intent(context: android.content.Context, uri: Uri, displayName: String?) =
            intent(context, uri).putExtra(EXTRA_DISPLAY_NAME, displayName)

        fun intent(
            context: android.content.Context,
            uri: Uri,
            displayName: String?,
            preferredViewMode: io.github.gretchycat.infiniselect.FileViewMode,
        ) =
            intent(context, uri, displayName)
                .putExtra(FileSelectionContract.EXTRA_PREFERRED_VIEW_MODE, preferredViewMode.name)
    }
}
