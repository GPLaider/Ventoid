package com.ventoid.app

import android.app.AlertDialog
import android.content.Context
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import com.ventoid.app.inspect.BootableImage
import com.ventoid.app.inspect.DataPartitionInfo
import com.ventoid.app.inspect.ExFatVolume

internal fun Context.imageScanLimitText(): String = getString(
    R.string.inspect_images_scan_limited,
    ExFatVolume.MAX_SCAN_ENTRIES,
    ExFatVolume.MAX_SCAN_DEPTH,
)

internal fun createBootImageBrowser(context: Context, partition: DataPartitionInfo): AlertDialog {
    val builder = AlertDialog.Builder(context)
    val inflater = LayoutInflater.from(builder.context)
    val content = inflater.inflate(R.layout.dialog_boot_images, null)
    val search = content.findViewById<EditText>(R.id.image_search)
    val count = content.findViewById<TextView>(R.id.image_result_count)
    val list = content.findViewById<ListView>(R.id.image_list)
    val notice = content.findViewById<TextView>(R.id.image_scan_notice)
    notice.isVisible = partition.scanLimited
    if (partition.scanLimited) notice.text = context.imageScanLimitText()

    val images = partition.bootableImages.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.path })
    val adapter = object : ArrayAdapter<BootableImage>(builder.context, R.layout.item_boot_image) {
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView ?: inflater.inflate(R.layout.item_boot_image, parent, false)
            val image = getItem(position)!!
            row.findViewById<TextView>(R.id.image_path).text = image.path
            row.findViewById<TextView>(R.id.image_size).text = Formatter.formatShortFileSize(context, image.sizeBytes)
            return row
        }
    }
    list.adapter = adapter
    list.emptyView = content.findViewById(R.id.image_no_results)

    fun showMatches(query: String) {
        val matches = if (query.isEmpty()) images else images.filter { it.path.contains(query, ignoreCase = true) }
        adapter.setNotifyOnChange(false)
        adapter.clear()
        adapter.addAll(matches)
        adapter.notifyDataSetChanged()
        list.setSelection(0)
        count.text = context.getString(R.string.inspect_images_result_count, matches.size, images.size)
    }

    search.doAfterTextChanged { showMatches(it?.toString()?.trim().orEmpty()) }
    showMatches("")
    content.requestFocus()
    return builder.setTitle(R.string.inspect_images_dialog_title)
        .setView(content)
        .setPositiveButton(android.R.string.ok, null)
        .create()
}
