package com.infinifolder.overlay

import android.util.Xml
import com.infinifolder.model.ProviderResult
import com.infinifolder.model.ResourceEntry
import com.infinifolder.model.ResourceRef
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.io.InputStream

/** Reads the optional presentation for a single embedded directory. */
internal object EmbeddedDirectoryLayout {
    private const val MAX_BYTES = 4096

    data class Presentation(
        val horizontal: Boolean,
        val visibleIcons: Int?,
        val slotWidthDp: Int?,
        val backgroundAlpha: Int?,
        val backgroundColor: Int?,
        val dockHeightDp: Int?,
        val animateMoves: Boolean,
        val borderAlpha: Int?,
        val borderColor: Int?,
        val borderWidthDp: Float?,
        val sortKey: String?,
        val sortDescending: Boolean?,
        val directoryIcons: String?,
        val viewMode: com.infinifolder.BrowserViewMode?,
    )

    fun read(
        entries: List<ResourceEntry>,
        open: (ResourceRef) -> ProviderResult<InputStream>,
    ): Presentation? {
        val file = entries.firstOrNull {
            with(it.metadata) {
                name == ".folder.xml" && !isDirectory && !isSymbolicLink &&
                    canRead && (sizeBytes ?: 0L) <= MAX_BYTES
            }
        } ?: return null
        return runCatching {
            val source = (open(file.ref) as? ProviderResult.Success)?.value ?: return null
            val bytes = ByteArray(MAX_BYTES + 1)
            val length = source.use { input ->
                var position = 0
                while (position < bytes.size) {
                    val count = input.read(bytes, position, bytes.size - position)
                    if (count < 0) break
                    position += count
                }
                position
            }
            if (length > MAX_BYTES) return null
            val parser = Xml.newPullParser().apply {
                setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
                setInput(ByteArrayInputStream(bytes, 0, length), "UTF-8")
            }
            if (parser.nextTag() != XmlPullParser.START_TAG || parser.name != "folder" ||
                parser.getAttributeValue(null, "version") != "1"
            ) return null
            val layout = parser.getAttributeValue(null, "layout")
            if (layout != null && layout != "horizontal" && layout != "vertical") return null
            val horizontal = layout == "horizontal"
            val count = if (horizontal) {
                when (val visible = parser.getAttributeValue(null, "visibleIcons")) {
                    null, "auto" -> null
                    else -> visible.toIntOrNull()?.takeIf { it in 1..64 } ?: return null
                }
            } else null
            val slotWidthText = parser.getAttributeValue(null, "slotWidthDp")
            val slotWidth = slotWidthText?.toIntOrNull()?.takeIf { it in 32..192 }
            if (slotWidthText != null && slotWidth == null) return null
            val alphaText = parser.getAttributeValue(null, "backgroundAlpha")
            val alpha = alphaText?.toDoubleOrNull()?.takeIf { it in 0.0..1.0 }
            if (alphaText != null && alpha == null) return null
            val colorText = parser.getAttributeValue(null, "backgroundColor")
            val color = colorText?.let(android.graphics.Color::parseColor)
            val dockHeightText = parser.getAttributeValue(null, "dockHeightDp")
            val dockHeight = dockHeightText?.toIntOrNull()?.takeIf { it in 56..200 }
            if (dockHeightText != null && dockHeight == null) return null
            val animateText = parser.getAttributeValue(null, "animateMoves")
            val animateMoves = when (animateText) {
                null, "false" -> false
                "true" -> true
                else -> return null
            }
            val borderAlphaText = parser.getAttributeValue(null, "borderAlpha")
            val borderAlpha = borderAlphaText?.toDoubleOrNull()?.takeIf { it in 0.0..1.0 }
            if (borderAlphaText != null && borderAlpha == null) return null
            val borderColorText = parser.getAttributeValue(null, "borderColor")
            val borderColor = borderColorText?.let { runCatching { android.graphics.Color.parseColor(it) }.getOrNull() }
            if (borderColorText != null && borderColor == null) return null
            val borderWidthText = parser.getAttributeValue(null, "borderWidthDp")
            val borderWidth = borderWidthText?.toFloatOrNull()?.takeIf { it in 0f..8f }
            if (borderWidthText != null && borderWidth == null) return null
            val sortKeyText = parser.getAttributeValue(null, "sortBy")
            val sortKey = sortKeyText?.takeIf { it in setOf("name", "size", "last_used", "type", "modified") }
            if (sortKeyText != null && sortKey == null) return null
            val sortDescendingText = parser.getAttributeValue(null, "sortDescending")
            val sortDescending = when (sortDescendingText) {
                null -> null
                "true" -> true
                "false" -> false
                else -> return null
            }
            val directoryIcons = parser.getAttributeValue(null, "directoryIcons")
            if (directoryIcons != null && directoryIcons !in setOf("folder", "category")) return null
            val viewModeText = parser.getAttributeValue(null, "viewMode")
            val viewMode = viewModeText?.let { text ->
                com.infinifolder.BrowserViewMode.entries.firstOrNull { it.name.equals(text, ignoreCase = true) }
            }
            if (viewModeText != null && viewMode == null) return null
            if (parser.nextTag() != XmlPullParser.END_TAG) return null
            var end = parser.next()
            while (end == XmlPullParser.TEXT && parser.isWhitespace) end = parser.next()
            if (end != XmlPullParser.END_DOCUMENT) return null
            Presentation(
                horizontal,
                count,
                slotWidth,
                alpha?.let { kotlin.math.round(it * 255).toInt() },
                color,
                dockHeight,
                animateMoves,
                borderAlpha?.let { kotlin.math.round(it * 255).toInt() },
                borderColor,
                borderWidth,
                sortKey,
                sortDescending,
                directoryIcons,
                viewMode,
            )
        }.getOrNull()
    }
}
