package com.infinifolder

import com.infinifolder.model.ProviderResult
import com.infinifolder.model.ResourceEntry
import com.infinifolder.model.ResourceRef
import com.infinifolder.storage.ContentReplacement
import com.infinifolder.storage.ContentRevision
import com.infinifolder.storage.StorageProvider
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import org.w3c.dom.Document
import org.w3c.dom.Node

/** Explicitly saved per-directory defaults; preserves unrelated .folder.xml metadata. */
internal object FolderConfiguration {
    private const val NAME = ".folder.xml"
    private const val MAX_BYTES = 4096
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<(android.net.Uri) -> Unit>()

    fun listen(listener: (android.net.Uri) -> Unit): AutoCloseable {
        listeners += listener
        return AutoCloseable { listeners -= listener }
    }

    fun notifySaved(folder: android.net.Uri) {
        listeners.forEach { listener -> runCatching { listener(folder) } }
    }

    data class Options(
        val categories: Boolean = false,
        val sortKey: String? = null,
        val sortDescending: Boolean? = null,
        val viewMode: BrowserViewMode? = null,
    )

    data class State(
        val file: ResourceEntry?,
        val bytes: ByteArray?,
        val options: Options,
        val children: List<ResourceEntry>,
    )

    fun load(provider: StorageProvider, folder: ResourceRef): State {
        val result = provider.list(folder)
        val children = result.valueOrThrow("Could not read folder settings")
        require(result is ProviderResult.Success && !result.isLoading && result.notice.isNullOrBlank()) {
            "Folder contents are incomplete; icon settings cannot be changed yet."
        }
        val file = children.singleOrNull { it.metadata.name == NAME }
        if (file == null) {
            require(children.none { it.metadata.name == NAME }) { "Multiple folder settings files found." }
            return State(null, null, Options(), children)
        }
        require(!file.metadata.isDirectory && !file.metadata.isSymbolicLink && file.metadata.canRead) {
            "Folder settings must be a readable regular file."
        }
        require((file.metadata.sizeBytes ?: 0L) <= MAX_BYTES) { "Folder settings are too large." }
        val bytes = provider.openRead(file.ref).valueOrThrow("Could not read folder settings").use {
            it.readBytesBounded()
        }
        return State(file, bytes, options(bytes), children)
    }

    fun save(provider: StorageProvider, folder: ResourceRef, state: State, options: Options, recoveryRoot: File): State {
        val updated = updatedXml(state.bytes, options)
        val file = state.file ?: run {
            // Do not overwrite metadata created after Properties was opened.
            require(load(provider, folder).file == null) { "Folder settings changed. Reopen Properties and try again." }
            provider.createFile(folder, NAME, "application/xml").valueOrThrow("Could not create folder settings").also {
                require(it.metadata.name == NAME) { "Folder settings were created with a different name. Reopen Properties and try again." }
            }
        }
        try {
            ContentReplacement.replace(provider, file.ref, updated, recoveryRoot,
                expectedRevision = ContentRevision.of(state.bytes ?: byteArrayOf()))
                .valueOrThrow("Could not save folder settings")
        } catch (error: Exception) {
            // A failed first save must not leave an empty, unparsable settings
            // file. Preserve nonempty data (including a concurrent edit).
            if (state.file == null) runCatching {
                val input = provider.openRead(file.ref).valueOrThrow("Could not read folder settings")
                if (input.use { it.read() < 0 }) provider.delete(file.ref)
            }
            throw error
        }
        return State(file, updated, options, state.children)
    }

    internal fun updatedXml(existing: ByteArray?, options: Options): ByteArray {
        val doc = document(existing ?: "<folder version=\"1\"/>".toByteArray())
        require(options.sortKey == null || options.sortKey in BrowserDefaults.SUPPORTED_SORTS)
        val root = doc.documentElement
        root.setAttribute("directoryIcons", if (options.categories) "category" else "folder")
        fun optional(name: String, value: String?) {
            if (value == null) root.removeAttribute(name) else root.setAttribute(name, value)
        }
        optional("sortBy", options.sortKey)
        optional("sortDescending", options.sortDescending?.toString())
        optional("viewMode", options.viewMode?.name?.lowercase(java.util.Locale.ROOT))
        val output = ByteArrayOutputStream()
        TransformerFactory.newInstance().newTransformer().apply {
            setOutputProperty(OutputKeys.ENCODING, "UTF-8")
            setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes")
        }.transform(DOMSource(doc), StreamResult(output))
        return output.toByteArray().also { require(it.size <= MAX_BYTES) { "Folder settings are too large." } }
    }

    internal fun options(bytes: ByteArray): Options {
        val root = document(bytes).documentElement
        val style = root.getAttribute("directoryIcons")
        require(style in setOf("", "folder", "category")) { "Unsupported folder icon setting." }
        val sort = root.getAttribute("sortBy").takeIf(String::isNotEmpty)
        require(sort == null || sort in BrowserDefaults.SUPPORTED_SORTS) { "Unsupported folder sort order." }
        val direction = root.getAttribute("sortDescending").takeIf(String::isNotEmpty)
        require(direction == null || direction in setOf("true", "false")) { "Unsupported folder sort direction." }
        val view = root.getAttribute("viewMode").takeIf(String::isNotEmpty)
        val mode = view?.let { value -> BrowserViewMode.entries.firstOrNull { it.name.equals(value, true) } }
        require(view == null || mode != null) { "Unsupported folder display mode." }
        return Options(style == "category", sort, direction?.toBooleanStrict(), mode)
    }

    private fun document(bytes: ByteArray): Document {
        require(bytes.size <= MAX_BYTES) { "Folder settings are too large." }
        // Folder metadata is UTF-8, matching the existing presentation reader.
        val text = bytes.toString(Charsets.UTF_8)
        require(!text.contains("<!DOCTYPE", ignoreCase = true) && !text.contains('\u0000')) {
            "Folder settings cannot contain document type declarations."
        }
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isExpandEntityReferences = false
        }
        val doc = factory.newDocumentBuilder().parse(ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)))
        val root = doc.documentElement
        require(root.tagName == "folder" && root.namespaceURI.isNullOrEmpty() && root.getAttribute("version") == "1") {
            "Unsupported folder settings; existing metadata was kept."
        }
        require((0 until root.childNodes.length).none {
            val node = root.childNodes.item(it)
            node.nodeType == Node.ELEMENT_NODE ||
                (node.nodeType in setOf(Node.TEXT_NODE, Node.CDATA_SECTION_NODE) && !node.textContent.isNullOrBlank())
        }) { "Folder settings cannot contain nested content." }
        return doc
    }

    private fun java.io.InputStream.readBytesBounded(): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(1024)
        while (output.size() <= MAX_BYTES) {
            val count = read(buffer, 0, minOf(buffer.size, MAX_BYTES + 1 - output.size()))
            if (count < 0) break
            output.write(buffer, 0, count)
        }
        return output.toByteArray().also { require(it.size <= MAX_BYTES) { "Folder settings are too large." } }
    }

    private fun <T> ProviderResult<T>.valueOrThrow(message: String): T = when (this) {
        is ProviderResult.Success -> value
        is ProviderResult.Failure -> throw IOException(this.message, cause)
        is ProviderResult.Unsupported -> throw IOException(message)
    }
}
