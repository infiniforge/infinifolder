package com.infinifolder.storage

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.os.Handler
import android.os.Looper
import com.infinifolder.archive.BlockDevice
import com.infinifolder.archive.asInputStream
import com.infinifolder.archive.requireDeviceRange
import com.infinifolder.model.*
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Physical disks presented to Vault as fixed-length, provider-owned image sources. */
class UsbDriveProvider(private val context: Context) : StorageProvider {
    override val id = "usbraw"
    override val features = BackendFeatures(randomRead = Support.SUPPORTED, randomWrite = Support.SUPPORTED,
        creation = CreationGuarantee.UNSUPPORTED, rename = Support.UNSUPPORTED, delete = Support.UNSUPPORTED)
    private val manager = context.getSystemService(UsbManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val drives = ConcurrentHashMap<String, Drive>()
    private val requests = ConcurrentHashMap<String, (Boolean) -> Unit>()
    private val requestIds = AtomicInteger()
    private val permissionAction = context.packageName + ".USB_RAW_PERMISSION"
    var onAccessChanged: () -> Unit = {}

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                permissionAction -> {
                    val token = intent.getStringExtra("request") ?: return
                    requests.remove(token)?.invoke(intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false))
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    @Suppress("DEPRECATION")
                    val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE) ?: return
                    drives.remove(device.deviceName)?.let { drive ->
                        drive.detached = true
                        onAccessChanged()
                        Thread({ drive.disconnect() }, "UsbDriveDetach").start()
                    }
                }
            }
        }
    }

    init {
        val permission = IntentFilter(permissionAction)
        val detach = IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED)
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, permission, Context.RECEIVER_NOT_EXPORTED)
            context.registerReceiver(receiver, detach, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            context.registerReceiver(receiver, permission)
            @Suppress("DEPRECATION")
            context.registerReceiver(receiver, detach)
        }
    }

    private inner class Drive(val device: UsbDevice) {
        val token = UUID.randomUUID().toString()
        val uri = ROOT.buildUpon().appendPath(token).appendPath("disk.img").build()
        val label = device.productName?.takeIf { it.isNotBlank() } ?: "USB drive %04x:%04x".format(device.vendorId, device.productId)
        @Volatile var detached = false
        @Volatile var unlocked = false
        @Volatile var capacity: Long? = null
        private var transport: UsbMassStorageDevice? = null
        private var leases = 0
        private var writers = 0

        private fun isPresent() = !detached && manager?.deviceList?.get(device.deviceName) == device
        private fun connection(): UsbMassStorageDevice {
            if (!isPresent()) throw IOException("USB drive was disconnected")
            if (manager?.hasPermission(device) != true) throw IOException("USB drive permission is required")
            // Android can bind a storage driver even when it cannot mount the
            // filesystem. Only detach that driver if no removable filesystem
            // is mounted. Android does not expose a reliable volume-to-USB mapping.
            val allowDriverDetach = runCatching {
                val storage = context.getSystemService(StorageManager::class.java)
                    ?: return@runCatching false
                storage.storageVolumes.none { it.isRemovable &&
                    it.state in setOf(Environment.MEDIA_MOUNTED, Environment.MEDIA_MOUNTED_READ_ONLY) }
            }.getOrDefault(false)
            return transport ?: UsbMassStorageDevice.open(manager, device, allowDriverDetach).also {
                transport = it
                capacity = it.size
            }
        }

        @Synchronized fun setWriteMode(value: Boolean) {
            if (value) {
                connection() // Keep the exclusive interface until the user locks or disconnects.
                unlocked = true
            } else {
                if (writers > 0) throw IOException("A USB write is in progress. Wait for it to finish before locking.")
                unlocked = false
                closeIdle()
            }
        }

        @Synchronized fun acquire(writable: Boolean): BlockDevice {
            if (writable && !unlocked) throw IOException("USB drive is locked")
            val session = connection()
            leases++
            if (writable) writers++
            return object : BlockDevice {
                override val size = session.size
                override val isReadOnly = !writable
                private var closed = false
                private var dirty = false

                override fun readAt(offset: Long, buffer: ByteArray, dstOffset: Int, length: Int): Int = synchronized(this@Drive) {
                    requireDeviceRange(offset, buffer, dstOffset, length)
                    verify()
                    val count = minOf(length.toLong(), (size - offset).coerceAtLeast(0L)).toInt()
                    if (count > 0) io { session.read(offset, buffer, dstOffset, count) }
                    count
                }

                override fun writeAt(offset: Long, buffer: ByteArray, srcOffset: Int, length: Int) = synchronized(this@Drive) {
                    requireDeviceRange(offset, buffer, srcOffset, length)
                    verify()
                    if (!writable || !unlocked) throw IOException("USB drive is locked")
                    if (offset > size || length > size - offset) throw IOException("Cannot extend a physical USB drive")
                    if (length > 0) {
                        dirty = true
                        io { session.write(offset, buffer, srcOffset, length) }
                    }
                }

                // An I/O failure may signal a removed or changed medium. Revoke
                // the write unlock and invalidate this connection for every lease.
                private fun io(action: () -> Unit) {
                    try { action() } catch (error: Exception) {
                        unlocked = false
                        transport = null
                        onAccessChanged()
                        runCatching { session.close() }
                        throw error
                    }
                }

                private fun verify() {
                    if (closed || detached || transport !== session) throw IOException("USB drive is disconnected or closed")
                }

                override fun flush() = synchronized(this@Drive) {
                    verify()
                    if (dirty) {
                        io { session.flush() }
                        dirty = false
                    }
                }

                override fun close() = synchronized(this@Drive) {
                    if (!closed) {
                        try { if (dirty && !detached && transport === session) flush() }
                        finally {
                            closed = true
                            leases--
                            if (writable) writers--
                            closeIdle()
                        }
                    }
                }
            }
        }

        private fun closeIdle() {
            if (leases == 0 && !unlocked) {
                transport?.close()
                transport = null
            }
        }

        @Synchronized fun disconnect() {
            detached = true
            unlocked = false
            transport?.close()
            transport = null
        }
    }

    private fun currentDrives(): List<Drive> {
        val attached = manager?.deviceList.orEmpty().values.filter { UsbMassStorageDevice.findInterface(it) != null }
        return attached.map { device ->
            drives.computeIfAbsent(device.deviceName) { Drive(device) }
        }
            .filterNot { it.detached }.sortedBy { it.label }
    }

    private fun find(uri: Uri): Drive? = currentDrives().firstOrNull { it.uri == uri }
    fun isDrive(uri: Uri) = owns(uri) && uri != ROOT
    fun isUnlocked(uri: Uri) = find(uri)?.unlocked == true
    fun label(uri: Uri): String? = if (uri == ROOT) "Raw USB drives" else if (isDrive(uri)) find(uri)?.label else null

    /** Only an explicit browser interaction requests Android USB permission. */
    fun requestAccess(uri: Uri, result: (Boolean) -> Unit) {
        val drive = find(uri)
        if (drive == null || manager == null) { result(false); return }
        if (manager.hasPermission(drive.device)) { result(true); return }
        val token = UUID.randomUUID().toString()
        requests[token] = { granted -> result(granted && find(uri) === drive && manager.hasPermission(drive.device)) }
        val flags = PendingIntent.FLAG_ONE_SHOT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val intent = PendingIntent.getBroadcast(context, requestIds.incrementAndGet(),
            Intent(permissionAction).setPackage(context.packageName).putExtra("request", token), flags)
        main.postDelayed({ requests.remove(token)?.invoke(false); intent.cancel() }, 120_000)
        try { manager.requestPermission(drive.device, intent) }
        catch (_: Exception) { requests.remove(token)?.invoke(false); intent.cancel() }
    }

    /** Called only after the explicit, per-drive confirmation in the browser. */
    fun setUnlocked(uri: Uri, value: Boolean): ProviderResult<Unit> = attempt {
        (find(uri) ?: throw IOException("USB drive disconnected")).setWriteMode(value)
        onAccessChanged()
    }

    override fun refForUri(uri: Uri): ResourceRef? =
        if (owns(uri)) ResourceRef(id, uri.toString()) else null

    private fun entry(uri: Uri, drive: Drive? = null) = ResourceEntry(
        ResourceRef(id, uri.toString()),
        if (drive == null) ResourceMetadata("Raw USB drives", "vnd.android.document/directory", null, null, true, canWrite = false)
        else ResourceMetadata(drive.label, "application/x-raw-disk-image", drive.capacity, null,
            false, canWrite = drive.unlocked, operationHints = mapOf(ResourceCapability.WRITE to Support.UNSUPPORTED)),
        uri,
    )

    override fun stat(ref: ResourceRef): ProviderResult<ResourceEntry> = attempt {
        val uri = Uri.parse(ref.documentId)
        if (uri == ROOT) entry(ROOT) else entry(uri, find(uri) ?: throw IOException("USB drive disconnected"))
    }

    override fun list(parent: ResourceRef): ProviderResult<List<ResourceEntry>> = attempt {
        if (Uri.parse(parent.documentId) != ROOT) throw IOException("Choose the drive to browse its filesystem")
        currentDrives().map { entry(it.uri, it) }
    }

    override fun parent(ref: ResourceRef): ProviderResult<ResourceRef?> =
        ProviderResult.Success(if (ref.documentId == ROOT.toString()) null else ResourceRef(id, ROOT.toString()))

    override fun deviceIdentity(ref: ResourceRef) = ref.documentId

    override fun openSeekable(ref: ResourceRef, writable: Boolean): ProviderResult<BlockDevice> = attempt {
        (find(Uri.parse(ref.documentId)) ?: throw IOException("USB drive disconnected")).acquire(writable)
    }

    override fun openRead(ref: ResourceRef): ProviderResult<InputStream> = when (val result = openSeekable(ref)) {
        is ProviderResult.Success -> ProviderResult.Success(object : java.io.FilterInputStream(result.value.asInputStream()) {
            override fun close() { try { super.close() } finally { result.value.close() } }
        })
        is ProviderResult.Failure -> result
        is ProviderResult.Unsupported -> result
    }

    override fun openWrite(ref: ResourceRef) = ProviderResult.Unsupported(ResourceCapability.WRITE)
    override fun createDirectory(parent: ResourceRef, name: String) = ProviderResult.Unsupported(ResourceCapability.CREATE)
    override fun createFile(parent: ResourceRef, name: String, mimeType: String) = ProviderResult.Unsupported(ResourceCapability.CREATE)
    override fun rename(ref: ResourceRef, name: String) = ProviderResult.Unsupported(ResourceCapability.RENAME)
    override fun delete(ref: ResourceRef) = ProviderResult.Unsupported(ResourceCapability.DELETE)
    override fun copy(source: ResourceRef, destination: ResourceRef) = ProviderResult.Unsupported(ResourceCapability.COPY)
    override fun move(source: ResourceRef, destination: ResourceRef) = ProviderResult.Unsupported(ResourceCapability.MOVE)

    private inline fun <T> attempt(block: () -> T): ProviderResult<T> =
        try { ProviderResult.Success(block()) } catch (error: Exception) {
            ProviderResult.Failure(error.message ?: "USB drive access failed", error)
        }

    companion object {
        val ROOT: Uri = Uri.parse("usbraw://drives")
        fun owns(uri: Uri) = uri.scheme == "usbraw" && uri.authority == "drives" &&
            uri.query == null && uri.fragment == null &&
            (uri.pathSegments.isEmpty() || (uri.pathSegments.size == 2 && uri.lastPathSegment == "disk.img"))
    }
}
