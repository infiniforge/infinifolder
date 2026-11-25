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

    data class Presentation(val visibleIcons: Int?, val backgroundAlpha: Int?)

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
            val count = if (layout == "horizontal") {
                (parser.getAttributeValue(null, "visibleIcons")?.toIntOrNull() ?: 5).coerceIn(2, 12)
            } else null
            val alphaText = parser.getAttributeValue(null, "backgroundAlpha")
            val alpha = alphaText?.toDoubleOrNull()?.takeIf { it in 0.0..1.0 }
            if (alphaText != null && alpha == null) return null
            if (parser.nextTag() != XmlPullParser.END_TAG) return null
            var end = parser.next()
            while (end == XmlPullParser.TEXT && parser.isWhitespace) end = parser.next()
            if (end != XmlPullParser.END_DOCUMENT) return null
            Presentation(count, alpha?.let { kotlin.math.round(it * 255).toInt() })
        }.getOrNull()
    }
}
