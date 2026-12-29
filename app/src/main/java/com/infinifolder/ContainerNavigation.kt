package com.infinifolder

import com.infinifolder.archive.ArchiveFormats
import com.infinifolder.model.ResourceEntry
import com.infinifolder.storage.FileMagicDetector
import com.infinifolder.storage.FileMagicResult
import com.infinifolder.storage.ProviderStreams
import com.infinifolder.storage.StorageRuntime

/**
 * Automatic navigation requires a real Vault read, off the UI thread. Known archive filenames
 * can request that read even when their wrapper has no recognized prefix; MIME alone cannot.
 */
internal object ContainerNavigation {
    fun verify(runtime: StorageRuntime, entry: ResourceEntry): Boolean =
        verifyContent(
            ArchiveFormats.isDiscImage(entry.metadata.name, entry.metadata.mimeType),
            detect = {
                if (runtime.local.owns(entry.uri))
                    FileMagicDetector.detect(runtime.local.fileFor(entry.uri), true)
                else
                    FileMagicDetector.detectFromSource(
                        entry.metadata.name,
                        entry.metadata.mimeType,
                        ProviderStreams.resource(
                            runtime.provider,
                            entry.ref,
                            entry.metadata,
                            positional =
                                FileMagicDetector.requiresPositionalProbe(
                                    entry.metadata.name,
                                    entry.metadata.mimeType,
                                ),
                        ),
                    )
            },
            readContainer = { runtime.archives.getArchiveTree(entry.uri) },
            archiveCandidate = ArchiveFormats.isDefaultBrowsableArchive(entry.metadata.name),
        )

    internal fun verifyContent(
        imageCandidate: Boolean,
        detect: () -> FileMagicResult?,
        readContainer: () -> Unit,
        archiveCandidate: Boolean = false,
    ): Boolean =
        try {
            // A recognized container name is only a hint, never proof. Still let
            // the real reader make the final decision when a bounded content probe
            // cannot read a nested/provider-backed entry.
            val magic = try {
                detect()
            } catch (cancelled: java.io.InterruptedIOException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            // Some raw filesystems have no distinctive prefix. Only their real parser
            // may confirm them; an extension or provider MIME is never confirmation.
            if (
                !imageCandidate && !archiveCandidate &&
                    magic?.isArchiveOrDiscImage != true &&
                    !ArchiveFormats.isDefaultBrowsableArchive("", magic?.mimeType.orEmpty())
            )
                false
            else {
                readContainer()
                true
            }
        } catch (cancelled: java.io.InterruptedIOException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
}
