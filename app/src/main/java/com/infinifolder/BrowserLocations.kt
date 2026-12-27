package com.infinifolder

import android.net.Uri
import com.infinifolder.apps.AppsUri
import com.infinifolder.storage.ContainerLinksProvider
import com.infinifolder.storage.LocalStorageProvider
import com.infinifolder.storage.PartialDownloadsProvider
import com.infinifolder.storage.RecentExternalLinksProvider
import java.io.File

/** Navigation destinations for browser pages, not filesystem/protocol capabilities. */
internal object BrowserLocations {
    const val SCHEME = "infinifolder-location"
    data class Location(val key: String, val title: String, val iconName: String, val fallback: String)
    private val locations = listOf(
        Location("internal_shared", "Internal shared storage", "drive-harddisk", "📱"),
        Location("application_public", "Application public", "folder-application-public", "▦"),
        Location("installed_apps", "Installed Applications", "start-here-android", "▦"),
        Location("saf_locations", "SAF", "folder-saf", "🔐"),
        Location("network", "Network", "folder-network", "📁"),
        Location("network_browse", "Browse local network connections", "folder-network", "🌐"),
        Location("partial_downloads", "Unfinished downloads", "folder-download", "⬇"),
        Location("external_link_history", "Recent external links", "document-open-recent", "🕘"),
        Location("pin_board", "Pinboard", "folder-pinboard", "📌"),
        Location("virtual-root", "Virtual root", "user-home", "🏠")
    ).associateBy { it.key }
    fun forKey(key: String?) = locations[key]
    fun uri(key: String?) = forKey(key)?.let { Uri.Builder().scheme(SCHEME).authority(it.key).build() }
    fun owns(uri: Uri) = uri.scheme.equals(SCHEME, true)

    fun floatingDirectory(uri: Uri, local: LocalStorageProvider): Uri? = when (find(uri)?.key) {
        "internal_shared" -> local.rootUri
        "pin_board" -> local.uriFor(File(local.store.root, PinBoardDirectory.RELATIVE_PATH))
        "installed_apps" -> AppsUri.ROOT_URI
        "saf_locations" -> uri
        "network" -> local.uriFor(File(local.store.root, NetworkConnectionsDirectory.RELATIVE_PATH))
        "partial_downloads" -> PartialDownloadsProvider.ROOT
        "external_link_history" -> RecentExternalLinksProvider.ROOT
        "virtual-root" -> ContainerLinksProvider.ROOT
        "application_public" -> uri
        else -> null
    }

    fun find(uri: Uri): Location? = runCatching {
        if (owns(uri) && uri.isHierarchical && uri.userInfo == null && uri.port == -1 &&
            uri.path.orEmpty() in setOf("", "/") && uri.query == null && uri.fragment == null) locations[uri.host] else null
    }.getOrNull()
}
