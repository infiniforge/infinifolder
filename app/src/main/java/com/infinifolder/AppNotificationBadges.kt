package com.infinifolder

import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat
import com.infinifolder.apps.AppsUri
import com.infinifolder.overlay.LauncherFileDrags
import com.infinifolder.storage.LocalStorageProvider
import io.github.gretchycat.infiniselect.FileShortcut
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** Notification access is shared, while the full browser and Launch opt in independently. */
internal object AppNotificationBadges {
    private const val PREFS = "notification-badges"
    private const val FOLDER = "folder-enabled"
    private const val LAUNCH = "launch-enabled"
    private const val MAX_TREE_ENTRIES = 100_000
    private const val MAX_TREE_DEPTH = 128
    private val main = Handler(Looper.getMainLooper())
    private val listeners = linkedSetOf<() -> Unit>()
    private val workers = Executors.newFixedThreadPool(2) { task ->
        Thread(task, "FolderNotificationBadge").apply { isDaemon = true }
    }
    @Volatile private var packageCounts: Map<String, Int> = emptyMap()
    private var service: AppNotificationListener? = null

    fun enabled(context: Context, launch: Boolean): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(if (launch) LAUNCH else FOLDER, false)

    fun hasAccess(context: Context): Boolean = if (Build.VERSION.SDK_INT >= 27) {
        context.getSystemService(NotificationManager::class.java)
            .isNotificationListenerAccessGranted(component(context))
    } else {
        context.packageName in NotificationManagerCompat.getEnabledListenerPackages(context)
    }

    private fun component(context: Context) = ComponentName(context, AppNotificationListener::class.java)

    fun isActive(context: Context): Boolean = enabled(context, false) || enabled(context, true)

    fun setEnabled(context: Context, launch: Boolean, value: Boolean) {
        val app = context.applicationContext
        val changed = enabled(app, launch) != value
        if (changed) {
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(if (launch) LAUNCH else FOLDER, value).apply()
        }
        main.post {
            if (changed) {
                notifyViews(app)
                if (launch && !value) LauncherFileDrags.notifyNotificationBadgesChanged()
            }
            if (isActive(app) && hasAccess(app)) {
                if (service == null) runCatching { NotificationListenerService.requestRebind(component(app)) }
                else service?.scheduleUpdate()
            } else {
                service?.let { runCatching { it.requestUnbind() } }
                publish(app, emptyMap())
            }
        }
    }

    fun connected(listener: AppNotificationListener) {
        service = listener
        if (isActive(listener)) listener.scheduleUpdate() else runCatching { listener.requestUnbind() }
    }

    fun disconnected(listener: AppNotificationListener) {
        if (service !== listener) return
        service = null
        publish(listener, emptyMap())
    }

    fun publish(context: Context, counts: Map<String, Int>) {
        if (packageCounts == counts) return
        packageCounts = counts
        notifyViews(context)
    }

    private fun notifyViews(context: Context) {
        listeners.toList().forEach { it() }
        if (enabled(context, true)) LauncherFileDrags.notifyNotificationBadgesChanged()
    }

    fun listen(listener: () -> Unit): AutoCloseable {
        listeners.add(listener)
        return AutoCloseable { listeners.remove(listener) }
    }

    fun canBadge(context: Context, uri: Uri, directory: Boolean): Boolean {
        if (AppsUri.isAppUri(uri)) return true
        if (!directory && !uri.lastPathSegment.orEmpty().endsWith(".iflink", true)) return false
        return LocalStorageProvider(context.applicationContext).owns(uri)
    }

    /** Work is cancelled when a recycled or dismissed card no longer needs the result. */
    fun loadCount(context: Context, launch: Boolean, uri: Uri, directory: Boolean,
        result: (Int) -> Unit): Future<*>? {
        val counts = packageCounts
        if (!enabled(context, launch) || counts.isEmpty()) {
            result(0)
            return null
        }
        return workers.submit {
            val count = count(context, uri, directory, counts)
            if (!Thread.currentThread().isInterrupted) main.post { result(count) }
        }
    }

    /** Called off the UI thread by Folder's verified desktop appearance provider. */
    fun count(context: Context, launch: Boolean, uri: Uri, directory: Boolean): Int {
        if (!enabled(context, launch)) return 0
        return count(context, uri, directory, packageCounts)
    }

    fun counts(context: Context, launch: Boolean, entries: List<Pair<Uri, Boolean>>): IntArray {
        if (!enabled(context, launch)) return IntArray(entries.size)
        val snapshot = packageCounts
        return entries.map { (uri, directory) -> count(context, uri, directory, snapshot) }.toIntArray()
    }

    private fun count(context: Context, uri: Uri, directory: Boolean, counts: Map<String, Int>): Int {
        if (counts.isEmpty()) return 0
        if (AppsUri.isAppUri(uri)) return AppsUri.getPackageName(uri)?.let { counts[it] } ?: 0
        return runCatching {
            val local = LocalStorageProvider(context.applicationContext)
            if (!local.hasAccess() || !local.owns(uri)) return 0
            val path = local.fileFor(uri).toPath()
            if (Files.isSymbolicLink(path)) return 0
            val root = local.store.root.toPath().toRealPath()
            val real = path.toRealPath()
            if (!real.startsWith(root)) return 0
            if (directory && Files.isDirectory(real, NOFOLLOW_LINKS)) {
                val packages = linkedSetOf<String>()
                var visited = 0
                var complete = true
                Files.walkFileTree(real, object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (++visited > MAX_TREE_ENTRIES || real.relativize(dir).nameCount > MAX_TREE_DEPTH ||
                            Thread.currentThread().isInterrupted) {
                            complete = false
                            return FileVisitResult.TERMINATE
                        }
                        return FileVisitResult.CONTINUE
                    }
                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (++visited > MAX_TREE_ENTRIES || Thread.currentThread().isInterrupted) {
                            complete = false
                            return FileVisitResult.TERMINATE
                        }
                        if (attrs.isRegularFile) appLinkPackage(file)?.let { packages.add(it) }
                        return FileVisitResult.CONTINUE
                    }
                    override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                        complete = false
                        return FileVisitResult.CONTINUE
                    }
                })
                if (!complete || Thread.currentThread().isInterrupted) 0
                else packages.sumOf { counts[it] ?: 0 }
            } else appLinkPackage(real)?.let { counts[it] } ?: 0
        }.getOrDefault(0)
    }

    private fun appLinkPackage(path: Path): String? = runCatching {
        if (!path.fileName.toString().endsWith(".iflink", true) ||
            !Files.isRegularFile(path, NOFOLLOW_LINKS) || Files.size(path) > FileShortcut.MAX_BYTES) return null
        val output = ByteArrayOutputStream()
        Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
            val buffer = ByteArray(4096)
            while (true) {
                val size = input.read(buffer, 0, minOf(buffer.size, FileShortcut.MAX_BYTES + 1 - output.size()))
                if (size < 0) break
                if (size == 0 || output.size() + size > FileShortcut.MAX_BYTES) return null
                output.write(buffer, 0, size)
            }
        }
        val link = FileShortcut.decode(output.toString(Charsets.UTF_8.name()))
        val target = Uri.parse(link.targetUri)
        if (!link.targetIsDirectory && AppsUri.isAppUri(target)) AppsUri.getPackageName(target) else null
    }.getOrNull()
}

/** Collects only badge-eligible active notification counts, without retaining notification content. */
class AppNotificationListener : NotificationListenerService() {
    private val handler = Handler(Looper.getMainLooper())
    private val update = Runnable {
        if (!AppNotificationBadges.isActive(this)) return@Runnable
        val ranking = currentRanking ?: return@Runnable
        val active = runCatching { activeNotifications }.getOrNull() ?: return@Runnable
        val notifications = active.filter { item ->
            val rank = Ranking()
            item.user == android.os.Process.myUserHandle() &&
                ranking.getRanking(item.key, rank) && rank.canShowBadge()
        }
        val childGroups = notifications.filter { it.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0 }
            .mapTo(hashSetOf()) { it.groupKey }
        val counts = notifications.filterNot {
            it.notification.flags and Notification.FLAG_GROUP_SUMMARY != 0 && it.groupKey in childGroups
        }.groupBy { it.packageName }.mapValues { (_, items) ->
            // Apps can attach an inbox/message total to one notification.
            // Prefer that total; otherwise count the notification itself.
            items.sumOf { maxOf(1, it.notification.number).toLong() }
                .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
        AppNotificationBadges.publish(this, counts)
    }

    internal fun scheduleUpdate() {
        handler.removeCallbacks(update)
        handler.postDelayed(update, 200L)
    }

    override fun onListenerConnected() = AppNotificationBadges.connected(this)
    override fun onListenerDisconnected() {
        handler.removeCallbacks(update)
        AppNotificationBadges.disconnected(this)
    }
    override fun onNotificationPosted(sbn: StatusBarNotification?) = scheduleUpdate()
    override fun onNotificationRemoved(sbn: StatusBarNotification?) = scheduleUpdate()
    override fun onNotificationRankingUpdate(rankingMap: RankingMap?) = scheduleUpdate()
    override fun onDestroy() {
        handler.removeCallbacks(update)
        AppNotificationBadges.disconnected(this)
        super.onDestroy()
    }
}
