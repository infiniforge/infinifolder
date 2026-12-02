package com.infinifolder

import android.net.Uri
import com.infinifolder.storage.LocalStorageProvider
import java.io.File

/** The dock and Pin board already present their contents as launchers. */
internal object LinkBadgePresentation {
    fun show(local: LocalStorageProvider, directory: Uri?): Boolean {
        if (directory == null || !local.owns(directory)) return true
        return runCatching {
            val path = local.fileFor(directory).toPath().normalize()
            val root = local.store.root
            path != File(root, "infini/launch/dock").toPath().normalize() &&
                path != File(root, PinBoardDirectory.RELATIVE_PATH).toPath().normalize()
        }.getOrDefault(true)
    }
}
