package com.infinifolder

/** Artwork chosen from a target name/role cannot be shared by MIME source alone. */
internal object ResourceIconRenderKey {
    private val targetDependentSources = setOf(
        "theme_mime", "theme_category", "directory-theme", "container-theme",
        "place-theme", "browser-location",
    )

    fun build(sourceUri: String, sourceRevision: String, size: Int, sourceKind: String,
              targetUri: String, targetRevision: String): String = buildString {
        append("$sourceUri|$sourceRevision|$size|$sourceKind")
        if (sourceKind in targetDependentSources) append("|target=$targetUri|$targetRevision")
    }
}
