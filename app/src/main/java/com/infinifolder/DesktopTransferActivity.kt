package com.infinifolder

import com.infinifolder.overlay.LauncherFileDrags

/** Hosts the browser's transfer dialogs over the workspace that requested them. */
class DesktopTransferActivity : MainActivity() {
    override fun onStart() {
        super.onStart()
        if (!isFinishing) LauncherFileDrags.showDialog(this, true)
    }

    override fun onStop() {
        LauncherFileDrags.showDialog(this, false)
        super.onStop()
    }
}
