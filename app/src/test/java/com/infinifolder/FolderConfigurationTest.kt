package com.infinifolder

import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test

class FolderConfigurationTest {
    private fun root(bytes: ByteArray) = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        .parse(ByteArrayInputStream(bytes)).documentElement

    @Test fun newSettingsEnableAndExplicitlyDisableCategories() {
        val enabled = FolderConfiguration.updatedXml(null, FolderConfiguration.Options(categories = true))
        assertEquals("1", root(enabled).getAttribute("version"))
        assertEquals("category", root(enabled).getAttribute("directoryIcons"))
        val disabled = FolderConfiguration.updatedXml(enabled, FolderConfiguration.Options(categories = false))
        assertEquals("folder", root(disabled).getAttribute("directoryIcons"))
    }

    @Test fun preservesWindowSortAndUnknownAttributesIncludingEscapedValues() {
        val original = """<!-- keep --><folder version="1" layout="horizontal" visibleIcons="auto"
            sortBy="modified" sortDescending="true" backgroundAlpha="0.2"
            borderColor="#ffffff" future="A &amp; B &quot;C&quot;" directoryIcons="folder"/>""".toByteArray()
        val expected = root(original)
        val updated = FolderConfiguration.updatedXml(original, FolderConfiguration.options(original).copy(categories = true))
        val actual = root(updated)
        for (index in 0 until expected.attributes.length) {
            val attr = expected.attributes.item(index)
            if (attr.nodeName != "directoryIcons") assertEquals(attr.nodeValue, actual.getAttribute(attr.nodeName))
        }
        assertEquals("category", actual.getAttribute("directoryIcons"))
        assertTrue(updated.toString(Charsets.UTF_8).contains("<!-- keep -->"))
    }

    @Test fun roundTripsEverySortDirectionAndDisplayMode() {
        for (sort in listOf(null, "name", "size", "last_used", "type", "modified")) {
            for (direction in listOf(null, false, true)) {
                for (mode in listOf(null, BrowserViewMode.LIST, BrowserViewMode.GRID, BrowserViewMode.STAGGERED)) {
                    val expected = FolderConfiguration.Options(true, sort, direction, mode)
                    assertEquals(expected, FolderConfiguration.options(FolderConfiguration.updatedXml(null, expected)))
                }
            }
        }
    }

    @Test fun appDefaultsRemoveOnlyManagedOverrides() {
        val original = """<folder version="1" directoryIcons="category" sortBy="size" sortDescending="true"
            viewMode="staggered" backgroundAlpha="0.2"/>""".toByteArray()
        val updated = FolderConfiguration.updatedXml(original, FolderConfiguration.Options())
        assertEquals(FolderConfiguration.Options(), FolderConfiguration.options(updated))
        assertFalse(root(updated).hasAttribute("sortBy"))
        assertFalse(root(updated).hasAttribute("sortDescending"))
        assertFalse(root(updated).hasAttribute("viewMode"))
        assertEquals("0.2", root(updated).getAttribute("backgroundAlpha"))
    }

    @Test fun rejectsUnsupportedMetadataWithoutReplacingIt() {
        for (text in listOf("<other/>", "<folder version=\"2\"/>", "<folder version=\"1\"><child/></folder>",
            "<!DOCTYPE folder [<!ENTITY x SYSTEM 'file:///unreadable'>]><folder version=\"1\" value=\"&x;\"/>",
            "<folder version=\"1\"/>" + " ".repeat(4096))) {
            try {
                FolderConfiguration.updatedXml(text.toByteArray(), FolderConfiguration.Options(categories = true))
                fail("Accepted unsupported metadata")
            } catch (_: IllegalArgumentException) { }
        }
    }
}
