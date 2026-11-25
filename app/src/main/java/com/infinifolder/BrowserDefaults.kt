package com.infinifolder

import android.content.Context
import android.graphics.Color
import com.infinifolder.model.ResourceRef
import org.json.JSONObject
import java.security.MessageDigest

/** App-wide defaults for floating and embedded browsers. Directory metadata may override these. */
internal object BrowserDefaults {
    const val DEFAULT_SORT_KEY = "name"
    const val DEFAULT_SORT_DESCENDING = false
    const val DEFAULT_BACKGROUND_ALPHA = 20
    const val DEFAULT_BORDER_ALPHA = 50
    const val DEFAULT_BORDER_WIDTH_DP = 1f
    const val DEFAULT_BORDER_COLOR = 0xFFBAD8E4.toInt()

    data class WindowStyle(
        val backgroundColor: Int?,
        val backgroundAlpha: Int,
        val borderColor: Int,
        val borderAlpha: Int,
        val borderWidthDp: Float,
    )

    fun sortKey(context: Context): String {
        val preferences = context.getSharedPreferences("browser", Context.MODE_PRIVATE)
        return preferences.getString(
            "default_sort_key",
            preferences.getString("sort_key", DEFAULT_SORT_KEY),
        )?.takeIf { it in SUPPORTED_SORTS } ?: DEFAULT_SORT_KEY
    }

    fun sortDescending(context: Context): Boolean {
        val preferences = context.getSharedPreferences("browser", Context.MODE_PRIVATE)
        return preferences.getBoolean(
            "default_sort_descending",
            preferences.getBoolean("sort_descending", DEFAULT_SORT_DESCENDING),
        )
    }

    fun windowStyle(context: Context): WindowStyle {
        val preferences = context.getSharedPreferences("browser", Context.MODE_PRIVATE)
        return WindowStyle(
            backgroundColor = preferences.getString("default_window_background_color", null)
                ?.let { runCatching { Color.parseColor(it) }.getOrNull() },
            backgroundAlpha = preferences.getInt("default_window_background_alpha", DEFAULT_BACKGROUND_ALPHA).coerceIn(0, 100),
            borderColor = preferences.getString("default_window_border_color", null)
                ?.let { runCatching { Color.parseColor(it) }.getOrNull() } ?: DEFAULT_BORDER_COLOR,
            borderAlpha = preferences.getInt("default_window_border_alpha", DEFAULT_BORDER_ALPHA).coerceIn(0, 100),
            borderWidthDp = preferences.getFloat("default_window_border_width_dp", DEFAULT_BORDER_WIDTH_DP)
                .coerceIn(0f, 8f),
        )
    }

    val SUPPORTED_SORTS = setOf("name", "size", "last_used", "type", "modified")
}

/** Small, bounded last-opened index used only for the optional Last used sort. */
internal object ResourceUsageHistory {
    private const val HISTORY_KEY = "resource_last_used_v1"
    private const val MAX_ITEMS = 4096
    private val lock = Any()
    private var cachedHistory: Map<String, Long>? = null

    fun lastUsed(context: Context, refs: Collection<ResourceRef>): Map<ResourceRef, Long> = synchronized(lock) {
        val history = read(context)
        refs.associateWith { history[key(it)] ?: 0L }
    }

    fun record(context: Context, ref: ResourceRef) = synchronized(lock) {
        val values = read(context).toMutableMap()
        values[key(ref)] = System.currentTimeMillis()
        val retained = values.entries.sortedByDescending { it.value }.take(MAX_ITEMS)
        val json = JSONObject()
        retained.forEach { (itemKey, timestamp) -> json.put(itemKey, timestamp) }
        cachedHistory = retained.associate { it.key to it.value }
        context.getSharedPreferences("browser", Context.MODE_PRIVATE)
            .edit().putString(HISTORY_KEY, json.toString()).apply()
    }

    private fun read(context: Context): Map<String, Long> {
        cachedHistory?.let { return it }
        val raw = context.getSharedPreferences("browser", Context.MODE_PRIVATE).getString(HISTORY_KEY, null)
            ?: return emptyMap()
        val parsed = runCatching {
            val json = JSONObject(raw)
            buildMap {
                val keys = json.keys()
                while (keys.hasNext()) {
                    val itemKey = keys.next()
                    val timestamp = json.optLong(itemKey, 0L)
                    if (timestamp > 0L) put(itemKey, timestamp)
                }
            }
        }.getOrDefault(emptyMap())
        cachedHistory = parsed
        return parsed
    }

    private fun key(ref: ResourceRef): String {
        val identity = "${ref.providerId}\u0000${ref.documentId}".toByteArray(Charsets.UTF_8)
        return MessageDigest.getInstance("SHA-256").digest(identity).joinToString("") { "%02x".format(it) }
    }
}
