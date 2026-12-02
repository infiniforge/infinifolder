package com.infinifolder

import android.net.TestUri
import com.infinifolder.model.ResourceEntry
import com.infinifolder.model.ResourceMetadata
import com.infinifolder.model.ResourceRef
import org.junit.Assert.*
import org.junit.Test

class DirectoryLinkArtworkTest {
    private fun link(name: String = "03 Vacation.iflink") = ResourceEntry(
        ResourceRef("local", name),
        ResourceMetadata(name, "application/vnd.infinifolder.shortcut+json", 300, 1, false),
        TestUri("content://com.infinifolder.files/shared/infini/launch/dock/$name"),
    )

    @Test fun cachedFolderArtworkUsesTheTargetDirectoryRatherThanTheShortcutFile() {
        val link = link()
        val uri = TestUri("content://com.infinifolder.files/shared/infini/launch/programs/Photography")
        val restored = DirectoryLinkArtwork.targetEntry(link, uri, true, "vnd.android.document/directory")
        assertEquals(uri, restored.uri)
        assertEquals("Photography", restored.metadata.name)
        assertTrue(restored.metadata.isDirectory)
        assertEquals("vnd.android.document/directory", restored.metadata.mimeType)
        assertFalse(link.metadata.isDirectory)
        assertEquals("03 Vacation.iflink", link.metadata.name)
    }

    @Test fun directoryCacheProofStillWorksWithoutARecordedDirectoryMime() {
        val restored = DirectoryLinkArtwork.targetEntry(link(), TestUri("file:///programs/Social"), true, null)
        assertTrue(restored.metadata.isDirectory)
        assertEquals("Social", restored.metadata.name)
        assertEquals("vnd.android.document/directory", restored.metadata.mimeType)
    }

    @Test fun fileTargetsKeepTheirRecordedIdentity() {
        val restored = DirectoryLinkArtwork.targetEntry(link(), TestUri("file:///backups/data.zip"), false, "application/zip")
        assertFalse(restored.metadata.isDirectory)
        assertEquals("data.zip", restored.metadata.name)
        assertEquals("application/zip", restored.metadata.mimeType)
    }
}
