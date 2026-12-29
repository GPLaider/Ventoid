package com.ventoid.app

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.ventoid.app.operation.PackageOperations
import com.ventoid.app.operation.PackageTask
import com.ventoid.app.operation.UsbOperationState

/** Only constructed in the build that omits packaged boot images. */
internal class LocalPackagePanel(private val activity: AppCompatActivity) : PackagePanel {
    private val panel = activity.findViewById<ViewGroup>(R.id.local_package_host).apply {
        activity.layoutInflater.inflate(R.layout.panel_package, this, true)
        visibility = View.VISIBLE
    }
    private val status = panel.findViewById<TextView>(R.id.text_package_status)
    private val notice = panel.findViewById<TextView>(R.id.text_package_notice)
    private val importButton = panel.findViewById<Button>(R.id.button_import_package)
    private val removeButton = panel.findViewById<Button>(R.id.button_remove_package)
    private val sourceButton = panel.findViewById<Button>(R.id.button_package_source)
    private var dialog: AlertDialog? = null
    private val picker = activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && !PackageOperations.start(activity, PackageTask.IMPORT, uri)) {
            toast(R.string.package_operation_busy)
        }
    }

    init {
        importButton.setOnClickListener {
            try {
                picker.launch(arrayOf("*/*"))
            } catch (_: ActivityNotFoundException) {
                toast(R.string.package_picker_unavailable)
            }
        }
        removeButton.setOnClickListener {
            dialog?.dismiss()
            dialog = AlertDialog.Builder(activity)
                .setTitle(R.string.package_remove_confirm_title)
                .setMessage(R.string.package_remove_confirm_message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.package_remove_confirm_action) { _, _ ->
                    if (!PackageOperations.start(activity, PackageTask.REMOVE)) toast(R.string.package_operation_busy)
                }.show()
        }
        sourceButton.setOnClickListener {
            val page = Uri.parse("https://github.com/ventoy/Ventoy/releases/tag/v1.1.19")
            try {
                activity.startActivity(Intent(Intent.ACTION_VIEW, page))
            } catch (_: ActivityNotFoundException) {
                toast(R.string.package_source_unavailable)
            }
        }
        PackageOperations.start(activity, PackageTask.CHECK)
    }

    override fun render(state: UsbOperationState) {
        val local = state.localPackage
        status.setText(when (local.task) {
            PackageTask.CHECK -> R.string.package_status_checking
            PackageTask.IMPORT -> R.string.package_status_importing
            PackageTask.REMOVE -> R.string.package_status_clearing
            null -> when {
                local.ready -> R.string.package_status_ready
                local.present -> R.string.package_status_invalid
                else -> R.string.package_status_missing
            }
        })
        notice.visibility = if (local.notice == null) View.GONE else View.VISIBLE
        notice.text = local.notice?.let { activity.getString(it) }
        importButton.setText(if (local.present) R.string.package_import_again_button else R.string.package_import_button)
        removeButton.visibility = if (local.present) View.VISIBLE else View.GONE
        val enabled = !state.busy && local.task == null
        removeButton.isEnabled = enabled
        importButton.isEnabled = enabled
    }

    override fun close() {
        dialog?.dismiss()
    }

    private fun toast(message: Int) = Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
}
