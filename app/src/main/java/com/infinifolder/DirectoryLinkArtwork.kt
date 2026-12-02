package com.infinifolder

import android.net.Uri
import com.infinifolder.model.ResourceEntry
import com.infinifolder.model.ResourceMetadata

/** Target metadata for restoring directory-theme pixels; never used for provider I/O. */
internal object DirectoryLinkArtwork {
    fun targetEntry(link: ResourceEntry, target: Uri, directory: Boolean, mime: String?): ResourceEntry =
        link.copy(
            uri = target,
            metadata = ResourceMetadata(
                target.lastPathSegment?.substringAfterLast('/')?.takeIf(String::isNotBlank)
                    ?: link.metadata.name.removeSuffix(".iflink"),
                if (directory) "vnd.android.document/directory" else mime ?: "application/octet-stream",
                null, null, directory,
            ),
        )
}
