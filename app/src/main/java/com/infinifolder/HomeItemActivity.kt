package com.infinifolder

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import com.infinifolder.apps.AppsUri
import com.infinifolder.archive.ArchiveFormats
import com.infinifolder.archive.ArchiveUri
import com.infinifolder.model.*
import com.infinifolder.storage.*
import com.infinifolder.overlay.FloatingContainerService

/** Transparent dispatcher: storage containers float; browser-page links open their normal UI. */
class HomeItemActivity : Activity(), com.infinifolder.viewer.StartupDispatcher {
    private var pendingContainer: Uri? = null
    private var pendingContainerName: String? = null
    private var requestConsumed = false
    override fun onCreate(savedInstanceState: Bundle?) {
        com.infinifolder.viewer.DebugTools.activityStarting(this)
        val started = android.os.SystemClock.uptimeMillis()
        DiagnosticLog.record("home.dispatch.entered", "action=${intent.action}")
        val startupError = if (intent.data == null) com.infinifolder.viewer.DebugTools.startupError(this) else null
        if (startupError != null) setTheme(R.style.AppTheme)
        super.onCreate(savedInstanceState)
        if (startupError != null) {
            showStartupRecovery(startupError)
            return
        }
        DiagnosticLog.record("home.dispatch.created", "action=${intent.action} task=$taskId root=$isTaskRoot restored=${savedInstanceState != null}")
        com.infinifolder.theme.ThemeManager.init(applicationContext)
        DiagnosticLog.record("home.dispatch.theme-ready", "elapsedMs=${android.os.SystemClock.uptimeMillis() - started}")
        pendingContainer = savedInstanceState?.getString("container")?.let(Uri::parse)
        pendingContainerName = savedInstanceState?.getString("container_name")
        if (pendingContainer != null) return
        val restoredRequest = savedInstanceState?.getBoolean("request_consumed", false) == true ||
            intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        val uri = intent.data?.takeUnless { restoredRequest }
        // Do not retain the file/cache URI as this dispatcher's next launch.
        setIntent(Intent(this, HomeItemActivity::class.java).setAction(Intent.ACTION_MAIN))
        requestConsumed = true
        if (uri == null) {
            // The ordinary application icon opens the browser; resource pins stay
            // in this independent transparent task until their destination is ready.
            startActivity(Intent(this, MainActivity::class.java).setAction(Intent.ACTION_MAIN)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            finish()
            overridePendingTransition(0, 0)
            return
        }
        Thread {
            try {
                val provider = StorageRuntime.get(this).provider
                val ref = provider.refForUri(uri)
                val stat = ref?.let { provider.stat(it) }
                if (stat is ProviderResult.Failure) throw java.io.IOException(stat.message)
                var entry = (stat as? ProviderResult.Success)?.value
                var target = uri
                var displayName = entry?.metadata?.name
                if (entry != null && LinkResolver.kind(entry.metadata) != null) {
                    when (val link = LinkResolver.resolve(provider, entry)) {
                        is ProviderResult.Success -> {
                            entry = link.value.entry
                            target = link.value.uri
                            displayName = link.value.name
                        }
                        is ProviderResult.Failure -> throw java.io.IOException(link.message)
                        else -> Unit
                    }
                }
                val result = entry
                val verifiedContainer = result != null && !result.metadata.isDirectory &&
                    !ArchiveFormats.isPackagedFormat(result.metadata.name, result.metadata.mimeType) &&
                    ArchiveFormats.isDefaultBrowsableArchive(result.metadata.name, result.metadata.mimeType) &&
                    ContainerNavigation.verify(StorageRuntime.get(this), result)
                val containerName = displayName?.takeIf { it.isNotBlank() } ?: result?.metadata?.name
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    try {
                    when {
                        BrowserLocations.owns(target) -> openFull(target)
                        TermuxCommandLink.owns(target) -> TermuxCommandLink.launch(this, target) { finish() }
                        AppsUri.isAppUri(target) -> {
                            val packageName = AppsUri.getPackageName(target)
                            if (packageName == null) finish() else openProgramOrOfferInstall(packageName)
                        }
                        HomeItemRouting.opensExternally(target, result != null) -> openExternal(target)
                        result != null && (result.metadata.isDirectory || verifiedContainer) -> {
                            val container = if (result.metadata.isDirectory) result.uri else ArchiveUri.toArchiveUri(result.uri)
                            openContainer(container, containerName)
                        }
                        else -> openFull(target)
                    }
                    } catch (error: Exception) {
                        DiagnosticLog.record("home.shortcut.launch-failed", error = error)
                        Toast.makeText(this, error.message ?: "Cannot open shortcut", Toast.LENGTH_LONG).show()
                        finish()
                    }
                }
                HomeShortcuts.refreshPinned(applicationContext)
            } catch (error: Exception) {
                DiagnosticLog.record("home.shortcut.failed", error = error)
                runOnUiThread {
                    Toast.makeText(this, error.message ?: "Cannot open shortcut", Toast.LENGTH_LONG).show()
                    finish()
                }
            }
        }.start()
    }

    private fun openProgramOrOfferInstall(packageName: String) {
        val launch = packageManager.getLaunchIntentForPackage(packageName)
        if (launch != null) {
            startActivity(launch)
            finish()
            return
        }
        if (runCatching { packageManager.getApplicationInfo(packageName, 0) }.isSuccess) {
            runCatching {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            }.onFailure { error ->
                Toast.makeText(this, error.message ?: "Cannot open program settings", Toast.LENGTH_LONG).show()
            }
            finish()
            return
        }
        val market = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=${Uri.encode(packageName)}"))
        val web = Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=${Uri.encode(packageName)}"))
        android.app.AlertDialog.Builder(this)
            .setTitle("$packageName is not installed")
            .setMessage("Would you like to look for it in Google Play or another installed store?")
            .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
            .setPositiveButton("Find app") { _, _ ->
                val hasStore = runCatching {
                    packageManager.queryIntentActivities(market, PackageManager.MATCH_DEFAULT_ONLY).isNotEmpty()
                }.getOrDefault(false)
                runCatching { startActivity(Intent.createChooser(if (hasStore) market else web, "Find $packageName")) }
                    .onFailure { error -> Toast.makeText(this, error.message ?: "No store can open this app listing", Toast.LENGTH_LONG).show() }
                finish()
            }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun showStartupRecovery(report: String) {
        val density = resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val layout = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(layout) { view, insets ->
            val bars = insets.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.systemBars() or
                    androidx.core.view.WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(pad + bars.left, pad + bars.top, pad + bars.right, pad + bars.bottom)
            insets
        }
        layout.addView(android.widget.TextView(this).apply {
            text = "InfiniFolder couldn't start"
            textSize = 22f
        })
        layout.addView(android.widget.TextView(this).apply {
            text = "The previous startup failed. Copy this report to help diagnose the problem."
            textSize = 15f
        })
        val details = android.widget.TextView(this).apply { text = report; textSize = 12f; setTextIsSelectable(true) }
        layout.addView(android.widget.ScrollView(this).apply { addView(details) },
            android.widget.LinearLayout.LayoutParams(-1, 0, 1f))
        layout.addView(android.widget.Button(this).apply {
            text = "Copy crash report"
            setOnClickListener {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("InfiniFolder startup crash", report))
                Toast.makeText(this@HomeItemActivity, "Crash report copied", Toast.LENGTH_SHORT).show()
            }
        })
        layout.addView(android.widget.Button(this).apply {
            text = "Try opening InfiniFolder"
            setOnClickListener {
                try {
                    com.infinifolder.viewer.DebugTools.prepareStartupRetry()
                    (application as InfiniFolderApplication).initializeNormal()
                    com.infinifolder.viewer.DebugTools.clearStartupError(this@HomeItemActivity)
                    startActivity(Intent(this@HomeItemActivity, MainActivity::class.java).setAction(Intent.ACTION_MAIN))
                    finish()
                } catch (error: Exception) {
                    val nextReport = com.infinifolder.viewer.DebugTools.saveStartupError(this@HomeItemActivity, Thread.currentThread(), error)
                    showStartupRecovery(nextReport)
                } catch (error: LinkageError) {
                    val nextReport = com.infinifolder.viewer.DebugTools.saveStartupError(this@HomeItemActivity, Thread.currentThread(), error)
                    showStartupRecovery(nextReport)
                }
            }
        })
        setContentView(layout)
        androidx.core.view.ViewCompat.requestApplyInsets(layout)
    }

    private fun openContainer(uri: Uri, displayName: String? = null) {
        if (Settings.canDrawOverlays(this)) {
            DiagnosticLog.record("home.dispatch.overlay", "task=$taskId root=$isTaskRoot uri=$uri")
            startService(FloatingContainerService.intent(this, uri, displayName))
            // A dispatcher opened inside the main Folder task must background that task
            // before finishing, otherwise its full browser is revealed under the overlay.
            if (!isTaskRoot) moveTaskToBack(true)
            finish()
            overridePendingTransition(0, 0)
        } else {
            pendingContainer = uri
            pendingContainerName = displayName
            val theme = if (com.infinifolder.theme.ThemeManager.activeTheme.isDark) R.style.AppTheme_Dark else R.style.AppTheme
            android.app.AlertDialog.Builder(android.view.ContextThemeWrapper(this, theme)).setTitle("Display over other apps")
                .setMessage("Allow InfiniFolder to open this container in a floating window?")
                .setPositiveButton("Allow") { _, _ ->
                    startActivityForResult(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")), 1)
                }.setNegativeButton("Open in InfiniFolder") { _, _ -> openFull(uri) }
                .setOnCancelListener { finish() }.show()
        }
    }
    /** The resolved URL goes straight to its handler without constructing MainActivity. */
    private fun openExternal(uri: Uri) {
        val external = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(Intent(external).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (_: ActivityNotFoundException) {
            // Some non-web handlers accept VIEW without the browsable category.
            startActivity(external)
        }
        DiagnosticLog.record("home.dispatch.external", "scheme=${uri.scheme}")
        finish()
        overridePendingTransition(0, 0)
    }

    private fun openFull(uri: Uri) {
        startActivity(Intent(this, MainActivity::class.java).setAction(MainActivity.ACTION_HOME_ITEM_IN_APP).setData(uri)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
    }
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("container", pendingContainer?.toString())
        outState.putString("container_name", pendingContainerName)
        outState.putBoolean("request_consumed", requestConsumed)
    }
    @Deprecated("Android Activity result callback")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        pendingContainer?.let { if (Settings.canDrawOverlays(this)) openContainer(it, pendingContainerName) else openFull(it) }
    }
    companion object {
        fun intent(context: Context, uri: Uri) = Intent(context, HomeItemActivity::class.java)
            .setAction(MainActivity.ACTION_HOME_ITEM).setData(uri)
    }
}
