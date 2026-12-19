package com.example.ui

import android.text.format.DateFormat
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.data.DownloadEntry
import com.example.databinding.ItemDownloadEntryBinding
import com.example.downloads.HeliumDownloadManager
import java.util.Date

class DownloadsAdapter(
    private val onItemClick: (DownloadEntry) -> Unit,
    private val onActionClick: (DownloadEntry) -> Unit,
    private val onDeleteClick: (DownloadEntry) -> Unit
) : RecyclerView.Adapter<DownloadsAdapter.ViewHolder>() {

    private val items = mutableListOf<DownloadEntry>()

    fun submitList(newItems: List<DownloadEntry>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemDownloadEntryBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val entry = items[position]
        val ctx = holder.binding.root.context
        val b = holder.binding
        b.tvDownloadFileName.text = entry.fileName

        val time = DateFormat.format("MMM dd, HH:mm", Date(entry.createdAt))
        when (entry.status) {
            DownloadEntry.STATUS_DOWNLOADING -> {
                b.ivDownloadIcon.setImageResource(R.drawable.ic_download)
                b.ivDownloadIcon.setColorFilter(ctx.getColor(R.color.helium_blue_light))
                b.pbDownloadProgress.visibility = View.VISIBLE
                if (entry.totalBytes > 0L) {
                    val pct = ((entry.bytesDownloaded * 100L) / entry.totalBytes).toInt().coerceIn(0, 100)
                    b.pbDownloadProgress.isIndeterminate = false
                    b.pbDownloadProgress.setProgressCompat(pct, true)
                    b.tvDownloadMeta.text =
                        "$pct% • ${HeliumDownloadManager.formatBytes(entry.bytesDownloaded)} / ${HeliumDownloadManager.formatBytes(entry.totalBytes)}"
                } else {
                    b.pbDownloadProgress.isIndeterminate = true
                    b.tvDownloadMeta.text =
                        "Downloading… ${HeliumDownloadManager.formatBytes(entry.bytesDownloaded)}"
                }
                b.btnDownloadAction.visibility = View.VISIBLE
                b.btnDownloadAction.setImageResource(R.drawable.ic_close)
                b.btnDownloadAction.contentDescription = "Cancel download"
            }
            DownloadEntry.STATUS_FAILED, DownloadEntry.STATUS_CANCELLED -> {
                b.ivDownloadIcon.setImageResource(R.drawable.ic_info)
                b.ivDownloadIcon.setColorFilter(ctx.getColor(R.color.helium_badge_red))
                b.pbDownloadProgress.visibility = View.GONE
                val label = if (entry.status == DownloadEntry.STATUS_CANCELLED) "Cancelled" else "Failed"
                b.tvDownloadMeta.text = "$label • $time"
                b.btnDownloadAction.visibility = View.VISIBLE
                b.btnDownloadAction.setImageResource(R.drawable.ic_refresh)
                b.btnDownloadAction.contentDescription = "Retry download"
            }
            else -> {
                b.ivDownloadIcon.setImageResource(R.drawable.ic_download)
                b.ivDownloadIcon.setColorFilter(ctx.getColor(R.color.helium_green))
                b.pbDownloadProgress.visibility = View.GONE
                val sizeLabel = if (entry.totalBytes > 0L) {
                    HeliumDownloadManager.formatBytes(entry.totalBytes)
                } else if (entry.bytesDownloaded > 0L) {
                    HeliumDownloadManager.formatBytes(entry.bytesDownloaded)
                } else {
                    entry.mimeType
                }
                b.tvDownloadMeta.text = "$sizeLabel • $time"
                b.btnDownloadAction.visibility = View.VISIBLE
                b.btnDownloadAction.setImageResource(R.drawable.ic_folder)
                b.btnDownloadAction.contentDescription = "Open file"
            }
        }

        b.root.setOnClickListener { onItemClick(entry) }
        b.btnDownloadAction.setOnClickListener { onActionClick(entry) }
        b.btnDownloadDelete.setOnClickListener { onDeleteClick(entry) }
    }

    override fun getItemCount(): Int = items.size

    class ViewHolder(val binding: ItemDownloadEntryBinding) : RecyclerView.ViewHolder(binding.root)
}
