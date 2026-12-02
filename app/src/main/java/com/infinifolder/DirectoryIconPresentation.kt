package com.infinifolder

import android.net.Uri
import com.infinifolder.model.ResourceEntry
import com.infinifolder.shortcut.ShortcutInfo

/** The containing directory's metadata controls its child directory artwork. */
internal object DirectoryIconPresentation {
    private val styles = object : LinkedHashMap<String, Boolean>(256, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) = size > 8192
    }
    @Synchronized fun observe(entries: List<ResourceEntry>, style: String?) {
        entries.filter { it.metadata.isDirectory || ShortcutInfo.isShortcut(it.metadata.name, it.metadata.mimeType) }.forEach { styles[it.uri.toString()] = style == "category" }
    }
    @Synchronized fun categories(uri: Uri): Boolean = styles[uri.toString()] == true
    fun revision(uri: Uri) = if (categories(uri)) "category" else "folder"
}
