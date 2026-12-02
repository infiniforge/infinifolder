package com.infinifolder

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.ResultReceiver
import android.os.Build
import com.infinifolder.overlay.FloatingContainerService
import com.infinifolder.storage.ContainerLinksProvider
import io.github.gretchycat.infiniselect.FileSelectionContract
import io.github.gretchycat.infiniselect.StorageAccess

/** Thin exported adapter from libinfiniselect's intent protocol to the existing floating browser. */
class FileSelectionActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val saveMode = intent.action == FileSelectionContract.ACTION_SAVE
        if (!saveMode && intent.action != FileSelectionContract.ACTION_SELECT) {
            setResult(RESULT_CANCELED)
            finish()
            return
        }

        val mimeTypes = intent.getStringArrayListExtra(FileSelectionContract.EXTRA_MIME_TYPES).orEmpty()
        val progressReceiver = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(FileSelectionContract.EXTRA_PROGRESS_RECEIVER, ResultReceiver::class.java)
        } else @Suppress("DEPRECATION") (intent.getParcelableExtra(FileSelectionContract.EXTRA_PROGRESS_RECEIVER) as? ResultReceiver)
        val selectionResultReceiver = object : ResultReceiver(Handler(mainLooper)) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                when (resultCode) {
                    FileSelectionContract.RESULT_LOADING_STARTED,
                    FileSelectionContract.RESULT_LOADING_PROGRESS,
                    FileSelectionContract.RESULT_LOADING_FAILED -> progressReceiver?.send(resultCode, resultData ?: Bundle())
                    FileSelectionContract.RESULT_SELECTED -> if (saveMode) saveInSelectedDirectory(resultData ?: Bundle())
                        else if (intent.getBooleanExtra(StorageAccess.EXTRA_DIRECTORY_ONLY, false)) {
                            val directory = resultData?.getString(FileSelectionContract.EXTRA_SAVE_DIRECTORY)
                            if (directory == null) { setResult(RESULT_CANCELED); finish() }
                            else deliverSelection(Bundle().apply {
                                putString(FileSelectionContract.EXTRA_RESULT_URI, directory)
                                putString(FileSelectionContract.EXTRA_RESULT_MIME, StorageAccess.DIRECTORY_MIME_TYPE)
                            })
                        } else deliverSelection(resultData ?: Bundle())
                    FileSelectionContract.RESULT_FALLBACK -> {
                        setResult(RESULT_OK, Intent().putExtra(
                            FileSelectionContract.EXTRA_FALLBACK_TO_SOURCES, true
                        ).putExtra(
                            FileSelectionContract.EXTRA_FAILURE_MESSAGE,
                            resultData?.getString(FileSelectionContract.EXTRA_FAILURE_MESSAGE)
                        ))
                        finish()
                    }
                    else -> { setResult(RESULT_CANCELED); finish() }
                }
            }
        }
        val initialReference = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(FileSelectionContract.EXTRA_INITIAL_DIRECTORY, Uri::class.java)
        } else @Suppress("DEPRECATION") (intent.getParcelableExtra(FileSelectionContract.EXTRA_INITIAL_DIRECTORY) as? Uri)
        // The remembered value is a stable DocumentsProvider reference for external
        // consumers. Resolve it to the original backend URI before opening the
        // in-process browser, which routes backend URIs rather than SAF references.
        val initialDirectory = initialReference?.let {
            StorageDocumentsProvider.resolveReference(this, it)
        }
        val startUri = initialDirectory ?: ContainerLinksProvider.ROOT
        val startName = if (initialDirectory == null) "Virtual root" else null
        val start = FloatingContainerService.intent(this, startUri, startName)
            .putExtra(FloatingContainerService.EXTRA_SELECTION_MODE, true)
            .putExtra(FileSelectionContract.EXTRA_PREFERRED_VIEW_MODE,intent.getStringExtra(FileSelectionContract.EXTRA_PREFERRED_VIEW_MODE))
            .putStringArrayListExtra(FileSelectionContract.EXTRA_FILE_ACTION_IDS,
                intent.getStringArrayListExtra(FileSelectionContract.EXTRA_FILE_ACTION_IDS))
            .putStringArrayListExtra(FileSelectionContract.EXTRA_FILE_ACTION_LABELS,
                intent.getStringArrayListExtra(FileSelectionContract.EXTRA_FILE_ACTION_LABELS))
            .putExtra(FloatingContainerService.EXTRA_SELECTION_SAVE_MODE, saveMode || intent.getBooleanExtra(StorageAccess.EXTRA_DIRECTORY_ONLY, false))
            .putExtra(StorageAccess.EXTRA_DIRECTORY_ONLY, intent.getBooleanExtra(StorageAccess.EXTRA_DIRECTORY_ONLY, false))
            .putExtra(FileSelectionContract.EXTRA_SAVE_FILE_NAME,
                intent.getStringExtra(FileSelectionContract.EXTRA_SAVE_FILE_NAME))
            .putExtra(FloatingContainerService.EXTRA_ALLOW_MULTIPLE,
                intent.getBooleanExtra(FileSelectionContract.EXTRA_ALLOW_MULTIPLE, false))
            .putStringArrayListExtra(FloatingContainerService.EXTRA_SELECTION_MIME_TYPES, ArrayList(mimeTypes))
            .putStringArrayListExtra(FloatingContainerService.EXTRA_SELECTION_EXTENSIONS,
                ArrayList(intent.getStringArrayListExtra(FileSelectionContract.EXTRA_SUPPORTED_EXTENSIONS).orEmpty()))
            .putExtra(FloatingContainerService.EXTRA_HIDE_UNSUPPORTED,
                intent.getBooleanExtra(FileSelectionContract.EXTRA_HIDE_UNSUPPORTED, false))
            .putExtra(FloatingContainerService.EXTRA_ALLOW_RECURSIVE_AUDIO_DIRECTORIES,
                intent.getBooleanExtra(FileSelectionContract.EXTRA_ALLOW_RECURSIVE_AUDIO_DIRECTORIES, false))
            .putExtra(FileSelectionContract.EXTRA_NEW_FILE_MIME_TYPE,
                intent.getStringExtra(FileSelectionContract.EXTRA_NEW_FILE_MIME_TYPE))
            .putExtra(FileSelectionContract.EXTRA_NEW_FILE_EXTENSION,
                intent.getStringExtra(FileSelectionContract.EXTRA_NEW_FILE_EXTENSION))
            .putExtra(FloatingContainerService.EXTRA_SELECTION_SCROLL_Y,
                intent.getIntExtra(FileSelectionContract.EXTRA_INITIAL_SCROLL_Y, 0).coerceAtLeast(0))
            .putExtra(FloatingContainerService.EXTRA_SELECTION_RECEIVER, selectionResultReceiver)
        runCatching { startService(start) }.onFailure { error ->
            selectionResultReceiver.send(FileSelectionContract.RESULT_FALLBACK, Bundle().apply {
                putBoolean(FileSelectionContract.EXTRA_FALLBACK_TO_SOURCES, true)
                putString(FileSelectionContract.EXTRA_FAILURE_MESSAGE,
                    error.message ?: "InfiniFolder could not start its floating file selector")
            })
        }
    }

    private fun publicDirectory(value: String): String {
        if (value.isBlank()) return ""
        return value
    }

    private fun callerCanRead(source: Uri, uid: Int): Boolean {
        if (source.scheme != "content") return false
        val provider = source.authority?.let { packageManager.resolveContentProvider(it, 0) }
        if (provider?.applicationInfo?.uid == uid) return true
        if (checkUriPermission(source, -1, uid, Intent.FLAG_GRANT_READ_URI_PERMISSION) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED) return true
        // Newer Android versions can also validate provider-wide and provider-specific access.
        return Build.VERSION.SDK_INT >= 35 && checkContentUriPermissionFull(source, -1, uid,
            Intent.FLAG_GRANT_READ_URI_PERMISSION) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    private fun saveInSelectedDirectory(data: Bundle) {
        val directory = data.getString(FileSelectionContract.EXTRA_SAVE_DIRECTORY)?.let(Uri::parse)
        val source = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(FileSelectionContract.EXTRA_SAVE_SOURCE_URI, Uri::class.java)
        } else @Suppress("DEPRECATION") (intent.getParcelableExtra(FileSelectionContract.EXTRA_SAVE_SOURCE_URI) as? Uri)
        if (source != null) {
            val caller = callingPackage ?: callingActivity?.packageName
            val callerUid = caller?.let { runCatching { packageManager.getApplicationInfo(it, 0).uid }.getOrNull() }
            if (callerUid == null || !callerCanRead(source, callerUid)) {
                finishSave(false, error = "The caller must hold read access to the source document", directory = directory)
                return
            }
        }
        val requestedName = intent.getStringExtra(FileSelectionContract.EXTRA_SAVE_FILE_NAME)
        val safeRequestedName = requestedName?.takeIf { it.isNotBlank() }
        val mime = intent.getStringExtra(FileSelectionContract.EXTRA_SAVE_MIME_TYPE) ?: "application/octet-stream"
        val expectedSize = intent.getLongExtra(FileSelectionContract.EXTRA_SAVE_SOURCE_SIZE, -1L).takeIf { it >= 0L }
        if (directory == null || source == null || safeRequestedName == null) {
            finishSave(false, error = "The save request is incomplete", directory = directory)
            return
        }
        val saveDirectory = directory ?: return
        val sourceUri = source ?: return
        val initialName = safeRequestedName ?: return
        if (initialName != initialName.substringAfterLast('/') || initialName in setOf(".", "..") ||
            initialName.contains('\\') || initialName.contains('\u0000')) {
            finishSave(false, error = "The requested filename is invalid", directory = directory)
            return
        }
        Thread({
            val result = runCatching {
                val provider = com.infinifolder.storage.StorageRuntime.get(applicationContext).provider
                val parent = provider.refForUri(saveDirectory) ?: error("InfiniFolder cannot write to this location")
                val parentEntry = when (val stat = provider.stat(parent)) {
                    is com.infinifolder.model.ProviderResult.Success -> stat.value
                    is com.infinifolder.model.ProviderResult.Failure -> error(stat.message)
                    is com.infinifolder.model.ProviderResult.Unsupported -> error("This location cannot be checked for write access")
                }
                check(parentEntry.metadata.isDirectory) { "Choose a directory to save into" }
                val names = when (val listing = provider.list(parent)) {
                    is com.infinifolder.model.ProviderResult.Success -> com.infinifolder.storage.StorageSafety.complete(listing).map { it.metadata.name.lowercase(java.util.Locale.ROOT) }.toHashSet()
                    is com.infinifolder.model.ProviderResult.Failure -> error(listing.message)
                    is com.infinifolder.model.ProviderResult.Unsupported -> error("This location cannot list existing files safely")
                }
                val dot = initialName.lastIndexOf('.').takeIf { it > 0 }
                val stem = dot?.let { initialName.substring(0, it) } ?: initialName
                val extension = dot?.let { initialName.substring(it) }.orEmpty()
                var name = initialName
                var suffix = 2
                while (name.lowercase(java.util.Locale.ROOT) in names) {
                    name = "$stem ($suffix)$extension"
                    suffix++
                }
                val created = when (val create = provider.createFile(parent, name, mime)) {
                    is com.infinifolder.model.ProviderResult.Success -> create.value
                    is com.infinifolder.model.ProviderResult.Failure -> error(create.message)
                    is com.infinifolder.model.ProviderResult.Unsupported -> error("This location cannot create files")
                }
                try {
                    val input = StorageAccess.openRead(this, sourceUri) ?: error("The playlist data could not be opened")
                    val output = when (val opened = provider.openWrite(created.ref)) {
                        is com.infinifolder.model.ProviderResult.Success -> opened.value
                        is com.infinifolder.model.ProviderResult.Failure -> error(opened.message)
                        is com.infinifolder.model.ProviderResult.Unsupported -> error("This location cannot write files")
                    }
                    var written = 0L
                    input.use { stream -> output.use { target ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val count = stream.read(buffer)
                            if (count < 0) break
                            target.write(buffer, 0, count)
                            written += count
                        }
                        target.flush()
                    } }
                    if (expectedSize != null) check(written == expectedSize) { "The saved file size did not match the source" }
                    val finalEntry = (provider.stat(created.ref) as? com.infinifolder.model.ProviderResult.Success)?.value
                    finalEntry?.metadata?.sizeBytes?.let { check(it == written) { "The saved file size did not match the written data" } }
                    name to created.uri
                } catch (error: Throwable) {
                    runCatching { provider.delete(created.ref) }
                    throw error
                }
            }
            runOnUiThread {
                result.fold(
                    { (name, uri) -> finishSave(true, name, uri, directory = directory) },
                    { error ->
                        com.infinifolder.storage.DiagnosticLog.record("infiniselect.save.failed", error = error)
                        finishSave(false, error = error.message ?: "Could not save file", directory = directory)
                    }
                )
            }
        }, "InfiniFolderSaveSelection").start()
    }

    private fun finishSave(success: Boolean, name: String? = null, uri: Uri? = null,
        error: String? = null, directory: Uri? = null) {
        val result = Intent().putExtra(FileSelectionContract.EXTRA_SAVE_SUCCESS, success)
        if (success) {
            result.putExtra(FileSelectionContract.EXTRA_SAVE_RESULT_NAME, name)
            uri?.let { source ->
                val document = StorageDocumentsProvider.reference(this, source)
                result.data = document
                result.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                result.clipData = android.content.ClipData.newRawUri(name ?: "Saved document", document)
            }
        } else result.putExtra(FileSelectionContract.EXTRA_SAVE_ERROR, error)
        directory?.let {
            val reference = publicDirectory(it.toString())
            result.putExtra(FileSelectionContract.EXTRA_SAVE_DIRECTORY, reference)
            result.putExtra(FileSelectionContract.EXTRA_SAVE_DIRECTORY_REFERENCE, reference)
        }
        setResult(RESULT_OK, result)
        finish()
    }

    private fun deliverNewFile(data: Bundle) {
        val recipientPackage = callingPackage ?: callingActivity?.packageName
        val claimedRecipient = intent.getStringExtra(FileSelectionContract.EXTRA_REQUESTING_PACKAGE)
        if (recipientPackage == null || (claimedRecipient != null && claimedRecipient != recipientPackage)) {
            setResult(RESULT_CANCELED, Intent().putExtra(FileSelectionContract.EXTRA_FAILURE_MESSAGE,
                "Could not verify the requesting application"))
            finish()
            return
        }
        val directorySource = data.getString(FileSelectionContract.EXTRA_RESULT_DIRECTORY)
            ?.takeIf(String::isNotBlank)?.let(Uri::parse)
        val mimeType = intent.getStringExtra(FileSelectionContract.EXTRA_NEW_FILE_MIME_TYPE)
        if (directorySource == null || mimeType.isNullOrBlank()) {
            setResult(RESULT_CANCELED, Intent().putExtra(FileSelectionContract.EXTRA_FAILURE_MESSAGE,
                "The new-file request is incomplete"))
            finish()
            return
        }
        val directoryReference = publicDirectory(directorySource.toString())
        val directoryAccess = runCatching {
            StorageDocumentsProvider.reference(this, Uri.parse(directoryReference))
        }.getOrElse { error ->
            setResult(RESULT_CANCELED, Intent().putExtra(FileSelectionContract.EXTRA_FAILURE_MESSAGE,
                error.message ?: "Could not share the selected directory"))
            finish()
            return
        }
        val grantFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching { grantUriPermission(recipientPackage, directoryAccess, grantFlags) }.onFailure { error ->
            setResult(RESULT_CANCELED, Intent().putExtra(FileSelectionContract.EXTRA_FAILURE_MESSAGE,
                error.message ?: "Could not grant access to the selected directory"))
            finish()
            return
        }
        val result = Intent().setData(directoryAccess).apply {
            addFlags(grantFlags)
            clipData = android.content.ClipData.newRawUri("New file directory", directoryAccess)
            putExtra(FileSelectionContract.EXTRA_RESULT_IS_NEW_FILE, true)
            putExtra(FileSelectionContract.EXTRA_RESULT_DIRECTORY, directoryAccess.toString())
            putExtra(FileSelectionContract.EXTRA_RESULT_DIRECTORY_REFERENCE, directoryReference)
            putExtra(FileSelectionContract.EXTRA_RESULT_DIRECTORY_NAME,
                data.getString(FileSelectionContract.EXTRA_RESULT_DIRECTORY_NAME).orEmpty())
            putExtra(FileSelectionContract.EXTRA_RESULT_NEW_FILE_MIME_TYPE, mimeType)
            intent.getStringExtra(FileSelectionContract.EXTRA_NEW_FILE_EXTENSION)?.let {
                putExtra(FileSelectionContract.EXTRA_RESULT_NEW_FILE_EXTENSION, it)
            }
            putExtra(FileSelectionContract.EXTRA_RESULT_SCROLL_Y,
                data.getInt(FileSelectionContract.EXTRA_RESULT_SCROLL_Y, 0).coerceAtLeast(0))
        }
        setResult(RESULT_OK, result)
        finish()
    }

    /** Return a real grantable Folder document for directory or editable selections. */
    private fun deliverProviderSelection(sources: List<Uri>, recipient: String, directoryOnly: Boolean, writable: Boolean) {
        Thread({
            val result = runCatching {
                require(sources.isNotEmpty()) { "No location was selected" }
                val provider = com.infinifolder.storage.StorageRuntime.get(applicationContext).provider
                val items = sources.map { source ->
                    val ref = provider.refForUri(source) ?: error("This location is unavailable")
                    val entry = (provider.stat(ref) as? com.infinifolder.model.ProviderResult.Success)?.value
                        ?: error("The selected location could not be inspected")
                    check(!directoryOnly || entry.metadata.isDirectory) { "Choose a directory" }
                    check(!writable || entry.metadata.canWrite) { "The selected location is read-only" }
                    val document = StorageDocumentsProvider.reference(this, source)
                    val access = if (directoryOnly) io.github.gretchycat.infiniselect.DocumentAccess.directoryDocument(
                        io.github.gretchycat.infiniselect.DocumentAccess.directoryTree(document)) else document
                    Triple(source, entry, access)
                }
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                    (if (writable) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0) or
                    (if (directoryOnly) Intent.FLAG_GRANT_PREFIX_URI_PERMISSION else 0)
                val treeGrants = if (directoryOnly) items.map {
                    io.github.gretchycat.infiniselect.DocumentAccess.directoryTree(it.third)
                } else emptyList()
                (items.map { it.third } + treeGrants).distinct().forEach { grantUriPermission(recipient, it, flags) }
                fun mime(entry: com.infinifolder.model.ResourceEntry) = if (entry.metadata.isDirectory)
                    StorageAccess.DIRECTORY_MIME_TYPE else entry.metadata.mimeType.ifBlank { "application/octet-stream" }
                Intent().setDataAndType(items.first().third, mime(items.first().second)).apply {
                    addFlags(flags)
                    clipData = android.content.ClipData.newRawUri(items.first().second.metadata.name, items.first().third).also { clip ->
                        items.drop(1).forEach { clip.addItem(android.content.ClipData.Item(it.third)) }
                        treeGrants.forEach { clip.addItem(android.content.ClipData.Item(it)) }
                    }
                    putExtra(FileSelectionContract.EXTRA_RESULT_URI, items.first().third.toString())
                    putExtra(FileSelectionContract.EXTRA_RESULT_AUTHORITATIVE_URI, items.first().first.toString())
                    putExtra(FileSelectionContract.EXTRA_RESULT_NAME, items.first().second.metadata.name)
                    putExtra(FileSelectionContract.EXTRA_RESULT_MIME, mime(items.first().second))
                    putStringArrayListExtra(FileSelectionContract.EXTRA_RESULT_URIS, ArrayList(items.map { it.third.toString() }))
                    putStringArrayListExtra(FileSelectionContract.EXTRA_RESULT_AUTHORITATIVE_URIS, ArrayList(items.map { it.first.toString() }))
                    putStringArrayListExtra(FileSelectionContract.EXTRA_RESULT_NAMES, ArrayList(items.map { it.second.metadata.name }))
                    putStringArrayListExtra(FileSelectionContract.EXTRA_RESULT_MIMES, ArrayList(items.map { mime(it.second) }))
                }
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.fold({ setResult(RESULT_OK, it) }, { error ->
                    setResult(RESULT_CANCELED, Intent().putExtra(FileSelectionContract.EXTRA_FAILURE_MESSAGE, error.message))
                })
                finish()
            }
        }, "FolderGrantSelection").start()
    }

    private fun deliverSelection(data: Bundle) {
        if (data.getBoolean(FileSelectionContract.EXTRA_RESULT_IS_NEW_FILE, false)) {
            deliverNewFile(data)
            return
        }
        val recipientPackage = callingPackage ?: callingActivity?.packageName
        val claimedRecipient = intent.getStringExtra(FileSelectionContract.EXTRA_REQUESTING_PACKAGE)
        if (recipientPackage == null || (claimedRecipient != null && claimedRecipient != recipientPackage)) {
            setResult(RESULT_CANCELED, Intent().putExtra(FileSelectionContract.EXTRA_FAILURE_MESSAGE,
                "Could not verify the requesting application"))
            finish()
            return
        }
        val sources = data.getStringArrayList(FileSelectionContract.EXTRA_RESULT_URIS)
            ?.map(Uri::parse).orEmpty().ifEmpty {
                listOfNotNull(data.getString(FileSelectionContract.EXTRA_RESULT_URI)?.let(Uri::parse))
            }
        if (intent.getBooleanExtra(StorageAccess.EXTRA_DIRECTORY_ONLY, false) ||
            intent.getBooleanExtra(StorageAccess.EXTRA_WRITABLE, false)) {
            deliverProviderSelection(sources, recipientPackage,
                intent.getBooleanExtra(StorageAccess.EXTRA_DIRECTORY_ONLY, false),
                intent.getBooleanExtra(StorageAccess.EXTRA_WRITABLE, false))
            return
        }
        val names = data.getStringArrayList(FileSelectionContract.EXTRA_RESULT_NAMES).orEmpty()
            .ifEmpty { listOfNotNull(data.getString(FileSelectionContract.EXTRA_RESULT_NAME)) }
        val mimes = data.getStringArrayList(FileSelectionContract.EXTRA_RESULT_MIMES).orEmpty()
            .ifEmpty { listOf(data.getString(FileSelectionContract.EXTRA_RESULT_MIME) ?: "application/octet-stream") }
        val sizes = data.getLongArray(FileSelectionContract.EXTRA_RESULT_SIZES)
            ?: longArrayOf(data.getLong(FileSelectionContract.EXTRA_RESULT_SIZE, -1L))
        val directoryUris = data.getStringArrayList(FileSelectionContract.EXTRA_ITEM_DIRECTORY_URIS).orEmpty()
        val directoryNames = data.getStringArrayList(FileSelectionContract.EXTRA_ITEM_DIRECTORY_NAMES).orEmpty()
        val directoryCoverSources = data.getStringArrayList(
            FileSelectionContract.EXTRA_ITEM_DIRECTORY_COVER_URIS).orEmpty()
        val iconAuthorities = data.getIntArray(FileSelectionContract.EXTRA_ITEM_ICON_AUTHORITIES)
            ?: data.getInt(FileSelectionContract.EXTRA_RESULT_ICON_AUTHORITY, -1)
                .takeIf { it >= 0 }?.let { intArrayOf(it) } ?: IntArray(sources.size)
        val iconReferences = data.getStringArrayList(FileSelectionContract.EXTRA_ITEM_ICON_AUTHORITATIVE_URIS)
            ?: listOfNotNull(data.getString(FileSelectionContract.EXTRA_RESULT_ICON_AUTHORITATIVE_URI))
        val iconRevisions = data.getStringArrayList(FileSelectionContract.EXTRA_ITEM_ICON_REVISIONS)
            ?: listOfNotNull(data.getString(FileSelectionContract.EXTRA_RESULT_ICON_REVISION))
        // The relay is for this session's reads. Persist the backend address itself
        // so clients can ask InfiniSelect for a fresh relay after it expires.
        val sourceReferences = sources.map(Uri::toString)
        val directoryReferences = sources.indices.map { index ->
            directoryUris.getOrNull(index)?.takeIf(String::isNotBlank).orEmpty()
        }
        val directoryAccessUris = sources.indices.map { index ->
            directoryUris.getOrNull(index)?.takeIf(String::isNotBlank)?.let { source ->
                StorageDocumentsProvider.reference(this, Uri.parse(source)).toString()
            }.orEmpty()
        }
        val directoryCoverReferences = sources.indices.map { index ->
            directoryCoverSources.getOrNull(index)?.takeIf(String::isNotBlank)?.let { sourceText ->
                sourceText
            }.orEmpty()
        }
        if (sources.isEmpty() || names.size != sources.size) {
            setResult(RESULT_CANCELED)
            finish()
            return
        }
        val relays = runCatching {
            FileSelectionRelayProvider.registerAll(this, sources.mapIndexed { index, source ->
                FileSelectionRelayProvider.RegistrationRequest(source, names[index],
                    mimes.getOrElse(index) { "application/octet-stream" },
                    sizes.getOrNull(index)?.takeIf { it >= 0L })
            })
        }.getOrElse {
            setResult(RESULT_CANCELED, Intent().putExtra(FileSelectionContract.EXTRA_FAILURE_MESSAGE,
                it.message ?: "Could not share this file"))
            finish()
            return
        }
        // Preserve only a URI to each distinct cover. Do not read or decode image
        // bytes while building a recursive playlist; the viewer fills the folder
        // icon asynchronously after the queue is available.
        val coverRequestsBySource = linkedMapOf<String, FileSelectionRelayProvider.RegistrationRequest>()
        directoryCoverSources.asSequence().filter(String::isNotBlank).distinct().forEach { sourceText ->
            runCatching {
                val source = Uri.parse(sourceText)
                val name = source.lastPathSegment?.substringAfterLast('/')?.takeIf(String::isNotBlank) ?: "cover"
                val guessedMime = com.infinifolder.mime.MimeRegistry.guess(name)
                FileSelectionRelayProvider.RegistrationRequest(source, name,
                    guessedMime.takeIf { it.startsWith("image/", ignoreCase = true) } ?: "image/*", null)
            }.onSuccess { request -> coverRequestsBySource[sourceText] = request }
                .onFailure { error -> com.infinifolder.storage.DiagnosticLog.record(
                    "infiniselect.cover-relay.failed", "source=$sourceText", error) }
        }
        val coverRelaysBySource = runCatching {
            FileSelectionRelayProvider.registerAll(this, coverRequestsBySource.values.toList())
                .let { uris -> coverRequestsBySource.keys.zip(uris).toMap() }
        }.getOrElse { error ->
            com.infinifolder.storage.DiagnosticLog.record("infiniselect.cover-relay.failed", error = error)
            emptyMap()
        }
        val ungrantedCoverRelays = hashSetOf<Uri>()
        // The result passes through libinfiniselect before it reaches the viewer.
        // Grant the selected relay URIs to that calling package directly so the
        // intermediate Activity can safely forward a multi-item ClipData result.
        // Selection results arrive through a ResultReceiver, not a conventional
        // Activity result callback. Use the requesting package supplied by the
        // picker library before the framework's optional caller fields.
        run {
            val recipient = recipientPackage
            val grantFailure = runCatching {
                relays.forEach { relay ->
                    grantUriPermission(recipient, relay, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                directoryAccessUris.filter(String::isNotBlank).distinct().forEach { accessUri ->
                    grantUriPermission(recipient, Uri.parse(accessUri), Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                coverRelaysBySource.values.distinct().forEach { relay ->
                    runCatching { grantUriPermission(recipient, relay, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                        .onFailure { error ->
                            ungrantedCoverRelays += relay
                            com.infinifolder.storage.DiagnosticLog.record(
                                "infiniselect.cover-grant.failed", "recipient=$recipient", error)
                        }
                }
            }.exceptionOrNull()
            if (grantFailure != null) {
                com.infinifolder.storage.DiagnosticLog.record(
                    "infiniselect.grant.failed", "recipient=$recipient count=${relays.size}", grantFailure)
                setResult(RESULT_CANCELED, Intent().putExtra(FileSelectionContract.EXTRA_FAILURE_MESSAGE,
                    grantFailure.message ?: "Could not grant access to the selected files"))
                finish()
                return
            }
            com.infinifolder.storage.DiagnosticLog.record(
                "infiniselect.grant", "recipient=$recipient count=${relays.size}")
        }
        val directoryCoverRelays = sources.indices.map { index ->
            directoryCoverSources.getOrNull(index)?.let(coverRelaysBySource::get)
                ?.takeUnless(ungrantedCoverRelays::contains)?.toString().orEmpty()
        }
        val name = names.first()
        val mime = mimes.firstOrNull()?.takeIf(String::isNotBlank) ?: "application/octet-stream"
        val result = Intent().setDataAndType(relays.first(), if (relays.size == 1) mime else "*/*").apply {
            // InfiniFolder selection relays do not support persistable grants;
            // the app grants each relay directly to the requesting package.
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            putExtra(FileSelectionContract.EXTRA_RESULT_URI, relays.first().toString())
            putExtra(FileSelectionContract.EXTRA_RESULT_AUTHORITATIVE_URI, sourceReferences.first())
            putExtra(FileSelectionContract.EXTRA_RESULT_NAME, name)
            data.getString(FileSelectionContract.EXTRA_RESULT_FILE_ACTION)?.let { action ->
                if(action in intent.getStringArrayListExtra(FileSelectionContract.EXTRA_FILE_ACTION_IDS).orEmpty())
                    putExtra(FileSelectionContract.EXTRA_RESULT_FILE_ACTION,action)
            }
            putExtra(FileSelectionContract.EXTRA_RESULT_MIME, mime)
            putExtra(FileSelectionContract.EXTRA_RESULT_SIZE, sizes.firstOrNull() ?: -1L)
            data.getString(FileSelectionContract.EXTRA_RESULT_DIRECTORY)?.let {
                val authoritative = publicDirectory(it)
                val content = StorageDocumentsProvider.reference(this@FileSelectionActivity,
                    Uri.parse(authoritative)).toString()
                putExtra(FileSelectionContract.EXTRA_RESULT_DIRECTORY, content)
                putExtra(FileSelectionContract.EXTRA_RESULT_DIRECTORY_REFERENCE, authoritative)
            }
            putExtra(FileSelectionContract.EXTRA_RESULT_SCROLL_Y,
                data.getInt(FileSelectionContract.EXTRA_RESULT_SCROLL_Y, 0).coerceAtLeast(0))
            putStringArrayListExtra(FileSelectionContract.EXTRA_RESULT_URIS, ArrayList(relays.map(Uri::toString)))
            putStringArrayListExtra(FileSelectionContract.EXTRA_RESULT_NAMES, ArrayList(names))
            putStringArrayListExtra(FileSelectionContract.EXTRA_RESULT_MIMES, ArrayList(mimes))
            putExtra(FileSelectionContract.EXTRA_RESULT_SIZES, sizes)
            putStringArrayListExtra(FileSelectionContract.EXTRA_RESULT_SOURCE_REFERENCES,
                ArrayList(sourceReferences))
            putStringArrayListExtra(FileSelectionContract.EXTRA_RESULT_AUTHORITATIVE_URIS,
                ArrayList(sourceReferences))
            putStringArrayListExtra(FileSelectionContract.EXTRA_ITEM_DIRECTORY_URIS,
                ArrayList(directoryAccessUris))
            putStringArrayListExtra(FileSelectionContract.EXTRA_ITEM_DIRECTORY_NAMES,
                ArrayList(relays.indices.map { directoryNames.getOrNull(it).orEmpty() }))
            putStringArrayListExtra(FileSelectionContract.EXTRA_ITEM_DIRECTORY_REFERENCES,
                ArrayList(directoryReferences))
            putStringArrayListExtra(FileSelectionContract.EXTRA_ITEM_DIRECTORY_AUTHORITATIVE_URIS,
                ArrayList(directoryReferences))
            putStringArrayListExtra(FileSelectionContract.EXTRA_ITEM_DIRECTORY_COVER_URIS,
                ArrayList(directoryCoverRelays))
            putStringArrayListExtra(FileSelectionContract.EXTRA_ITEM_DIRECTORY_COVER_REFERENCES,
                ArrayList(directoryCoverReferences))
            putStringArrayListExtra(FileSelectionContract.EXTRA_ITEM_DIRECTORY_COVER_AUTHORITATIVE_URIS,
                ArrayList(directoryCoverReferences))
            putExtra(FileSelectionContract.EXTRA_ITEM_ICON_AUTHORITIES,
                IntArray(sources.size) { iconAuthorities.getOrElse(it) { 0 }.coerceAtLeast(0) })
            putStringArrayListExtra(FileSelectionContract.EXTRA_ITEM_ICON_AUTHORITATIVE_URIS,
                ArrayList(sources.indices.map { iconReferences.getOrNull(it).orEmpty() }))
            putStringArrayListExtra(FileSelectionContract.EXTRA_ITEM_ICON_REVISIONS,
                ArrayList(sources.indices.map { iconRevisions.getOrNull(it).orEmpty() }))
            putExtra(FileSelectionContract.EXTRA_RESULT_ICON_AUTHORITY,
                data.getInt(FileSelectionContract.EXTRA_RESULT_ICON_AUTHORITY,
                    iconAuthorities.firstOrNull() ?: 0).coerceAtLeast(0))
            data.getString(FileSelectionContract.EXTRA_RESULT_ICON_AUTHORITATIVE_URI)?.let {
                putExtra(FileSelectionContract.EXTRA_RESULT_ICON_AUTHORITATIVE_URI, it)
            } ?: iconReferences.firstOrNull()?.takeIf(String::isNotBlank)?.let {
                putExtra(FileSelectionContract.EXTRA_RESULT_ICON_AUTHORITATIVE_URI, it)
            }
            data.getString(FileSelectionContract.EXTRA_RESULT_ICON_REVISION)?.let {
                putExtra(FileSelectionContract.EXTRA_RESULT_ICON_REVISION, it)
            } ?: iconRevisions.firstOrNull()?.takeIf(String::isNotBlank)?.let {
                putExtra(FileSelectionContract.EXTRA_RESULT_ICON_REVISION, it)
            }
            putExtra("displayName", name)
            putExtra("mimeType", mime)
            // Only content links carry Android URI grants. Authoritative backend
            // addresses (sftp://, archive://, etc.) travel in the typed extras.
            val grantUris: List<Uri> = (relays + coverRelaysBySource.values +
                directoryAccessUris.filter(String::isNotBlank).map(Uri::parse)).distinct()
            clipData = android.content.ClipData.newRawUri(name, grantUris.first()).apply {
                grantUris.drop(1).forEach { addItem(android.content.ClipData.Item(it)) }
            }
            flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
        }
        setResult(RESULT_OK, result)
        finish()
    }
}
