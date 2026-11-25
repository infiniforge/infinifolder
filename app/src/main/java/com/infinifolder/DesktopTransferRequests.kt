package com.infinifolder

import android.net.Uri
import android.os.IBinder
import android.os.SystemClock
import com.infinifolder.model.ResourceRef
import java.util.UUID

/** Short-lived requests issued only by the verified launcher provider. */
internal object DesktopTransferRequests {
    const val ACTION = "com.infinifolder.action.DESKTOP_TRANSFER"
    const val TOKEN = "desktop_transfer_token"
    const val DRAG_MIME = "application/vnd.infinifolder.desktop-transfer"
    private const val TTL_MILLIS = 30_000L
    private const val MAX_REQUESTS = 16

    data class Request(
        val source: Uri,
        val workspace: Uri,
        val destination: Uri?,
        val move: Boolean,
        val changed: IBinder?,
        val placeOnDesktop: ((ResourceRef) -> Unit)? = null,
    )

    private data class Pending<T>(val value: T, val expires: Long)
    private val pending = linkedMapOf<String, Pending<Request>>()
    private val dragging = linkedMapOf<String, Pending<Uri>>()

    @Synchronized
    fun register(request: Request): String = register(pending, request)

    @Synchronized
    fun take(token: String?): Request? = take(pending, token)

    @Synchronized
    fun registerDrag(source: Uri): String = register(dragging, source)

    @Synchronized
    fun takeDrag(token: String): Uri? = take(dragging, token)

    private fun <T> register(requests: MutableMap<String, Pending<T>>, value: T): String {
        val now = SystemClock.elapsedRealtime()
        requests.values.removeAll { it.expires < now }
        if (requests.size >= MAX_REQUESTS) requests.remove(requests.keys.first())
        return UUID.randomUUID().toString().also { requests[it] = Pending(value, now + TTL_MILLIS) }
    }

    private fun <T> take(requests: MutableMap<String, Pending<T>>, token: String?): T? =
        token?.let(requests::remove)?.takeIf { it.expires >= SystemClock.elapsedRealtime() }?.value
}
