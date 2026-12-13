package com.infinifolder.storage

import android.content.Context
import java.io.File
import java.nio.file.Files

/** Shared, user-visible data paths owned by the InfiniFolder application. */
internal object FolderDataPaths {
    private const val SHARED_ARCHIVE_CACHE = "infini/folder/cache"
    private const val LEGACY_SHARED_ARCHIVE_CACHE = "infinifolder/cache"
    private const val PRIVATE_ARCHIVE_CACHE = "infini/folder/cache"
    private const val LEGACY_PRIVATE_ARCHIVE_CACHE = "infinifolder/cache"

    fun archiveCacheRoot(context: Context, local: LocalStorageProvider): File {
        if (local.hasAccess()) {
            return prepare(
                File(local.store.root, LEGACY_SHARED_ARCHIVE_CACHE),
                File(local.store.root, SHARED_ARCHIVE_CACHE),
            )
        }
        val external = context.externalCacheDir
        if (external != null) {
            return prepare(
                File(external, LEGACY_PRIVATE_ARCHIVE_CACHE),
                File(external, PRIVATE_ARCHIVE_CACHE),
            )
        }
        return prepare(
            File(context.cacheDir, LEGACY_PRIVATE_ARCHIVE_CACHE),
            File(context.cacheDir, PRIVATE_ARCHIVE_CACHE),
        )
    }

    private fun prepare(legacy: File, target: File): File {
        migrate(legacy, target)
        // Recheck on every access: this user-visible disposable directory can
        // be removed while the provider graph remains alive.
        if (!target.isDirectory && !target.mkdirs() && !target.isDirectory) {
            DiagnosticLog.record("archive.cache.root-create-failed", "exists=${target.exists()} freeBytes=${target.parentFile?.usableSpace}")
            throw java.io.IOException("Cannot recreate infini/folder/cache. Check storage access and available space, then retry.")
        }
        return target
    }

    /** Merge interrupted/overlapping migrations without replacing newer cache entries. */
    private fun migrate(legacy: File, target: File) {
        runCatching {
            if (!legacy.exists() || !legacy.isDirectory || Files.isSymbolicLink(legacy.toPath()) ||
                legacy.canonicalFile == target.canonicalFile
            ) return
            target.parentFile?.mkdirs()
            if (!target.exists() && legacy.renameTo(target)) return
            if (!target.exists()) target.mkdirs()
            if (!target.isDirectory) return
            legacy.listFiles().orEmpty().forEach { source ->
                if (Files.isSymbolicLink(source.toPath())) return@forEach
                val destination = File(target, source.name)
                if (!destination.exists()) source.renameTo(destination)
                else if (source.isDirectory && destination.isDirectory) migrate(source, destination)
            }
            if (legacy.listFiles()?.isEmpty() == true) legacy.delete()
        }.onFailure { error ->
            DiagnosticLog.record("archive.cache.migration-failed", "legacy=${legacy.name}", error)
        }
    }
}
