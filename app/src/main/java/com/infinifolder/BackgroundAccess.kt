package com.infinifolder

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast

/** Optional system battery exemption. Foreground-operation/notification rules still apply. */
internal object BackgroundAccess {
    private const val ASKED = "background_battery_access_asked"
    fun allowed(context: Context): Boolean = runCatching {
        context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) == true
    }.getOrDefault(false)

    fun maybePrompt(activity: Activity, force: Boolean = false) {
        if (activity.isFinishing || activity.isDestroyed) return
        val preferences = activity.getSharedPreferences("browser", Context.MODE_PRIVATE)
        if (allowed(activity)) {
            if (force) Toast.makeText(activity, "Background battery access is already allowed", Toast.LENGTH_LONG).show()
            return
        }
        if (!force && preferences.getBoolean(ASKED, false)) return
        // Persist before showing either dialog, including dismissal/rotation/denial.
        preferences.edit().putBoolean(ASKED, true).apply()
        AlertDialog.Builder(activity)
            .setTitle("Allow background file operations")
            .setMessage("Allow InfiniFolder to ignore battery optimizations so file transfers and network access can continue while the screen is off or another app is open.")
            .setPositiveButton("Continue") { _, _ -> request(activity) }
            .setNegativeButton("Not now", null)
            .show()
    }

    private fun request(activity: Activity) {
        val intents = listOf(
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${activity.packageName}")),
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${activity.packageName}")),
        )
        for (intent in intents) {
            if (runCatching { activity.startActivity(intent) }.isSuccess) return
        }
        Toast.makeText(activity, "Open Android Settings → Apps → InfiniFolder → Battery to allow background use", Toast.LENGTH_LONG).show()
    }
}
