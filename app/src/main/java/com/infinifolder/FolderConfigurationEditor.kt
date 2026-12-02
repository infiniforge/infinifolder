package com.infinifolder

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import com.infinifolder.model.ResourceEntry
import com.infinifolder.storage.StorageProvider
import java.io.File
import java.util.concurrent.Executor

/** A separate editor: loading and changing controls never write folder metadata. */
internal object FolderConfigurationEditor {
    fun show(
        activity: Activity,
        context: Context,
        builder: AlertDialog.Builder,
        folder: ResourceEntry,
        writable: Boolean,
        provider: StorageProvider,
        executor: Executor,
        onSaved: (ResourceEntry, FolderConfiguration.State) -> Unit,
    ) {
        val padding = (20 * context.resources.displayMetrics.density).toInt()
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding / 2, padding, padding / 2)
        }
        layout.addView(TextView(context).apply {
            text = "Defaults for ${folder.metadata.name}. These apply when this folder is opened."
        })
        val categories = CheckBox(context).apply { text = "Show categories instead of folders" }
        layout.addView(categories)
        fun choice(label: String, values: List<String>): Spinner {
            layout.addView(TextView(context).apply {
                text = label
                setPadding(0, padding / 2, 0, 0)
            })
            return Spinner(context).apply {
                adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, values)
                layout.addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
        }
        val sortKeys = listOf(null, "name", "size", "last_used", "type", "modified")
        val sort = choice("Default sorting", listOf("App default", "Name", "Size", "Last used", "File type", "Modified time"))
        val directions = listOf(null, false, true)
        val direction = choice("Sort direction", listOf("App default", "Ascending", "Descending"))
        val viewModes = listOf(null, BrowserViewMode.LIST, BrowserViewMode.GRID, BrowserViewMode.STAGGERED)
        val mode = choice("Default display mode", listOf("App default", "List", "Rectangular grid", "Staggered grid"))
        val status = TextView(context).apply {
            text = "Loading folder configuration…"
            setPadding(0, padding / 2, 0, 0)
        }
        layout.addView(status)
        val controls = listOf(categories, sort, direction, mode)
        controls.forEach { it.isEnabled = false }
        val dialog = builder.setTitle("Folder configuration")
            .setView(ScrollView(context).apply { addView(layout) })
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save", null)
            .create()
        var closed = false
        var state: FolderConfiguration.State? = null
        dialog.setOnDismissListener { closed = true }
        dialog.show()
        val save: Button = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        save.isEnabled = false
        save.setOnClickListener {
            val original = state ?: return@setOnClickListener
            val options = FolderConfiguration.Options(
                categories.isChecked,
                sortKeys[sort.selectedItemPosition],
                directions[direction.selectedItemPosition],
                viewModes[mode.selectedItemPosition],
            )
            save.isEnabled = false
            controls.forEach { it.isEnabled = false }
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = false
            dialog.setCancelable(false)
            status.text = "Saving folder configuration…"
            executor.execute {
                val result = runCatching {
                    FolderConfiguration.save(provider, folder.ref, original, options, File(activity.filesDir, "save_recovery"))
                }
                activity.runOnUiThread {
                    result.getOrNull()?.let { onSaved(folder, it) }
                    if (closed || activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    result.fold(onSuccess = { dialog.dismiss() }, onFailure = { error ->
                        status.text = "Could not save: ${error.message}"
                        controls.forEach { it.isEnabled = true }
                        save.isEnabled = true
                        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = true
                        dialog.setCancelable(true)
                    })
                }
            }
        }
        executor.execute {
            val result = runCatching { FolderConfiguration.load(provider, folder.ref) }
            activity.runOnUiThread {
                if (closed || activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                result.fold(onSuccess = { loaded ->
                    state = loaded
                    val options = loaded.options
                    categories.isChecked = options.categories
                    sort.setSelection(sortKeys.indexOf(options.sortKey))
                    direction.setSelection(directions.indexOf(options.sortDescending))
                    mode.setSelection(viewModes.indexOf(options.viewMode))
                    val editable = writable && (loaded.file?.metadata?.canWrite ?: folder.metadata.canWrite)
                    controls.forEach { it.isEnabled = editable }
                    save.isEnabled = editable
                    status.text = if (editable) "Only Save writes these settings. Cancel leaves them unchanged."
                        else "This folder's configuration is read-only."
                }, onFailure = { error ->
                    status.text = "Configuration unavailable: ${error.message}"
                })
            }
        }
    }
}
