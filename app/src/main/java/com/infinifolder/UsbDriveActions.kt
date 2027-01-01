package com.infinifolder

import android.content.Context
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import com.infinifolder.archive.ArchiveUri
import com.infinifolder.model.ProviderResult
import com.infinifolder.storage.StorageRuntime

/** Both browser hosts use the same raw-drive authorization and write lock. */
internal object UsbDriveActions {
    const val unlockWarning = "Raw writes modify the physical disk immediately. Disconnecting the drive, interrupted writes, or another system using the disk can corrupt it and cause data loss. Eject any Android-mounted filesystem on this drive before unlocking. Enable writes only if you have a backup."

    fun attachLock(frame: FrameLayout, runtime: StorageRuntime, uri: Uri, toggle: (View) -> Unit) {
        if (!runtime.usbDrives.isDrive(uri)) return
        val unlocked = runtime.usbDrives.isUnlocked(uri)
        val density = frame.resources.displayMetrics.density
        val size = (28 * density).toInt()
        val button = TextView(frame.context).apply {
            text = if (unlocked) "🔓" else "🔒"
            textSize = 18f
            gravity = Gravity.CENTER
            contentDescription = if (unlocked) "Lock USB drive (read-only)" else "Unlock USB drive for writes"
            setBackgroundColor(com.infinifolder.theme.ThemeManager.activeTheme.background)
            setOnClickListener { toggle(this) }
        }
        frame.addView(button, FrameLayout.LayoutParams(size, size, Gravity.BOTTOM or Gravity.END))
    }

    fun open(context: Context, runtime: StorageRuntime, uri: Uri, stillCurrent: () -> Boolean, ready: (Uri) -> Unit) {
        if (!runtime.usbDrives.isDrive(uri)) return
        runtime.usbDrives.requestAccess(uri) { granted ->
            if (!stillCurrent()) return@requestAccess
            if (!granted) {
                Toast.makeText(context, "USB access denied or drive disconnected", Toast.LENGTH_LONG).show()
                return@requestAccess
            }
            // Navigation runs the real Vault parser using bounded random access.
            ready(ArchiveUri.toArchiveUri(uri))
        }
    }

    fun toggle(context: Context, runtime: StorageRuntime, uri: Uri, stillCurrent: () -> Boolean,
               confirm: (() -> Unit) -> Unit, refreshed: () -> Unit) {
        val unlock = !runtime.usbDrives.isUnlocked(uri)
        val perform = {
            runtime.usbDrives.requestAccess(uri) { granted ->
                if (stillCurrent() && granted) {
                    Thread({
                        val result = runtime.usbDrives.setUnlocked(uri, unlock)
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            if (stillCurrent()) {
                                if (result is ProviderResult.Failure)
                                    Toast.makeText(context, result.message, Toast.LENGTH_LONG).show()
                                refreshed()
                            }
                        }
                    }, "UsbWriteLock").start()
                } else if (stillCurrent()) {
                    Toast.makeText(context, "USB access denied or drive disconnected", Toast.LENGTH_LONG).show()
                }
            }
        }
        if (unlock) confirm(perform) else perform()
    }
}
