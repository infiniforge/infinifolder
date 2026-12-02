package com.infinifolder

import android.net.TestUri
import com.infinifolder.model.ResourceEntry
import com.infinifolder.model.ResourceMetadata
import com.infinifolder.model.ResourceRef
import org.junit.Assert.*
import org.junit.Test

class DirectoryIconPresentationTest {
    private fun entry(name: String, directory: Boolean = true) = ResourceEntry(
        ResourceRef("local", name), ResourceMetadata(name, "", null, null, directory), TestUri("file:///test/$name"))

    @Test fun categoryMetadataAppliesOnlyToChildDirectories() {
        val folder = entry("Music")
        val file = entry("Music.txt", false)
        DirectoryIconPresentation.observe(listOf(folder, file), "category")
        assertTrue(DirectoryIconPresentation.categories(folder.uri))
        assertFalse(DirectoryIconPresentation.categories(file.uri))
    }

    @Test fun shortcutPresentationBelongsToTheLinkRatherThanChangingItsTarget() {
        val link = entry("dock/03 Photography.iflink", false)
        val target = entry("programs/Photography")
        DirectoryIconPresentation.observe(listOf(target), "folder")
        DirectoryIconPresentation.observe(listOf(link), "category")
        assertTrue(DirectoryIconPresentation.categories(link.uri))
        assertFalse(DirectoryIconPresentation.categories(target.uri))
        DirectoryIconPresentation.observe(listOf(link), "folder")
        assertFalse(DirectoryIconPresentation.categories(link.uri))
        DirectoryIconPresentation.observe(listOf(link), "category")
        DirectoryIconPresentation.observe(listOf(link), null)
        assertFalse(DirectoryIconPresentation.categories(link.uri))
    }

    @Test fun explicitFolderSettingAndRemovingMetadataRestoreFolderArtwork() {
        val folder = entry("Books")
        DirectoryIconPresentation.observe(listOf(folder), "category")
        val categoryRevision = DirectoryIconPresentation.revision(folder.uri)
        DirectoryIconPresentation.observe(listOf(folder), "folder")
        assertFalse(DirectoryIconPresentation.categories(folder.uri))
        assertNotEquals(categoryRevision, DirectoryIconPresentation.revision(folder.uri))
        DirectoryIconPresentation.observe(listOf(folder), "category")
        DirectoryIconPresentation.observe(listOf(folder), null)
        assertFalse(DirectoryIconPresentation.categories(folder.uri))
    }
}
