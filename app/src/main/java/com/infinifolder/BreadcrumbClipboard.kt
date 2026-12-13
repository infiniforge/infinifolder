package com.infinifolder

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.widget.Toast
import com.infinifolder.storage.LocalStorageProvider

internal object BreadcrumbClipboard {
    fun copy(context: Context, local: LocalStorageProvider, uri: Uri): Boolean {
        val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return false
        val path = if (local.owns(uri)) runCatching { local.fileFor(uri).path }.getOrDefault(uri.toString())
            else uri.toString()
        clipboard.setPrimaryClip(ClipData.newPlainText("Folder path", path))
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(context, "Path copied", Toast.LENGTH_SHORT).show()
        return true
    }
}
