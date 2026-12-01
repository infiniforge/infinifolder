package com.infinifolder

import org.junit.Assert.*
import org.junit.Test

class ResourceIconRenderKeyTest {
    private fun key(target: String, source: String = "directory-theme", revision: String = "1") =
        ResourceIconRenderKey.build("infiniforge-icon://mime/directory/$source", "theme-v1", 64,
            source, "file:///storage/$target", revision)

    @Test fun ordinaryAndNamedFoldersNeverReplaceEachOthersPixels() {
        val cache = mutableMapOf<String, String>()
        for (name in listOf("ordinary", "Music", "home", "Download")) cache[key(name)] = name
        for (name in listOf("ordinary", "Music", "home", "Download")) assertEquals(name, cache[key(name)])
    }

    @Test fun otherTargetDependentThemeKindsKeepTheirOwnArtwork() {
        for (source in listOf("theme_mime", "theme_category", "container-theme", "place-theme", "browser-location"))
            assertNotEquals(source, key("first", source), key("second", source))
    }

    @Test fun renamingTheSameTargetCannotReuseItsPreviousRoleArtwork() {
        assertNotEquals(key("same", revision = "ordinary"), key("same", revision = "Music"))
    }

    @Test fun explicitArtworkSharedFromTheSameSourceStillSharesPixels() {
        assertEquals(key("first", "directory-cover"), key("second", "directory-cover"))
        assertEquals(key("first", "directory-icon"), key("second", "directory-icon"))
    }
}
