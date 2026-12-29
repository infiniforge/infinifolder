package com.infinifolder.overlay

import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.RemoteException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** Relays Folder-owned touch gestures and resolves drops against the live browser views. */
internal object LauncherFileDrags {
    const val BEGIN = 1
    const val MOVE = 2
    const val DROP = 3
    const val CANCEL = 4
    const val FLOATING = "floating"
    const val PROGRAMS = "programs"
    const val DOCK = "dock"

    private const val CALLBACK_DESCRIPTOR = "com.infiniforge.launch.HomeCallbacks"
    private const val CALLBACK_VERSION = 1
    private const val CALLBACK_DRAG = IBinder.FIRST_CALL_TRANSACTION
    private const val CALLBACK_REFRESH = IBinder.FIRST_CALL_TRANSACTION + 1
    private const val CALLBACK_ADD_TO_HOME = IBinder.FIRST_CALL_TRANSACTION + 2
    private const val CALLBACK_NOTIFICATION_BADGES = IBinder.FIRST_CALL_TRANSACTION + 3

    private class Host(val lifetime: IBinder, val callback: IBinder) {
        val death = IBinder.DeathRecipient { detach(lifetime) }
    }

    @Volatile private var host: Host? = null
    private val main = Handler(Looper.getMainLooper())
    private val browsers = linkedSetOf<FolderBrowserController>()
    private val dialogs = mutableSetOf<Any>()
    val attached: Boolean get() = host != null

    @Synchronized
    fun attach(lifetime: IBinder, callback: IBinder) {
        val newHost = Host(lifetime, callback)
        lifetime.linkToDeath(newHost.death, 0)
        host?.let { it.lifetime.unlinkToDeath(it.death, 0) }
        host = newHost
        if (!lifetime.isBinderAlive) detach(lifetime)
    }

    @Synchronized
    fun detach(lifetime: IBinder) {
        val previous = host?.takeIf { it.lifetime == lifetime } ?: return
        host = null
        previous.lifetime.unlinkToDeath(previous.death, 0)
    }

    fun send(action: Int, surface: String, x: Float, y: Float, token: String? = null,
        icon: Bitmap? = null, isLink: Boolean = false) {
        val callback = host?.callback ?: return
        transact(callback, CALLBACK_DRAG) { data ->
            data.writeInt(action)
            data.writeString(surface)
            data.writeFloat(x)
            data.writeFloat(y)
            data.writeString(token)
            data.writeParcelable(icon, 0)
            data.writeInt(if (isLink) 1 else 0)
        }
    }

    fun previewDockDrop(active: Boolean, localX: Float, localY: Float, screenX: Float, screenY: Float) {
        main.post {
            val live = browsers.toList().asReversed()
            val coveredByFloatingWindow = active && live.any {
                it.floatingLauncherDropTarget(screenX, screenY) != null
            }
            live.filter(FolderBrowserController::isEmbeddedDockSurface).forEach { browser ->
                browser.updateDockInsertionPreview(localX, localY, active && !coveredByFloatingWindow)
            }
        }
    }

    fun notifyHomeChanged(callback: IBinder?) {
        callback?.let { transact(it, CALLBACK_REFRESH) {} }
    }

    fun notifyHomeChanged() {
        host?.callback?.let { transact(it, CALLBACK_REFRESH) {} }
    }

    fun notifyNotificationBadgesChanged() {
        host?.callback?.let { transact(it, CALLBACK_NOTIFICATION_BADGES) {} }
    }

    fun addToHome(uri: Uri): Boolean {
        val callback = host?.callback ?: return false
        return transact(callback, CALLBACK_ADD_TO_HOME) { data -> data.writeString(uri.toString()) }
    }

    private inline fun transact(callback: IBinder, code: Int, write: (Parcel) -> Unit): Boolean {
        val data = Parcel.obtain()
        return try {
            data.writeInterfaceToken(CALLBACK_DESCRIPTOR)
            data.writeInt(CALLBACK_VERSION)
            write(data)
            callback.transact(code, data, null, IBinder.FLAG_ONEWAY)
        } catch (_: RemoteException) {
            // Home may have stopped while Folder finished a transfer or gesture.
            false
        } finally {
            data.recycle()
        }
    }

    fun add(browser: FolderBrowserController) {
        browsers.add(browser)
        if (dialogs.isNotEmpty()) browser.setLauncherTransferVisible(true)
    }

    fun remove(browser: FolderBrowserController) {
        browsers.remove(browser)
    }

    fun showDialog(owner: Any, visible: Boolean) {
        if (visible) dialogs.add(owner) else dialogs.remove(owner)
        browsers.forEach { it.setLauncherTransferVisible(dialogs.isNotEmpty()) }
    }

    fun refreshFloating() {
        main.post { browsers.forEach { it.refreshLauncherFloating() } }
    }

    data class Target(val directory: Uri, val folder: Uri?, val dockPosition: Int? = null)

    fun target(screenX: Float, screenY: Float, surface: String?, localX: Float, localY: Float): Target? {
        val query = FutureTask {
            val live = browsers.toList().asReversed()
            live.firstNotNullOfOrNull { it.floatingLauncherDropTarget(screenX, screenY) }
                ?: surface?.let { key -> live.firstNotNullOfOrNull { it.embeddedLauncherDropTarget(key, localX, localY) } }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) query.run() else main.post(query)
        return try {
            query.get(1, TimeUnit.SECONDS)
        } finally {
            query.cancel(false)
        }
    }
}
