package com.example.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.annotation.DrawableRes
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.databinding.ItemBrowserEntryBinding

data class PanelRowItem(
    val id: String,
    val title: String,
    val subtitle: String,
    val hasSwitch: Boolean = false,
    var isChecked: Boolean = false,
    @DrawableRes val secondaryIconRes: Int? = null,
    val secondaryContentDesc: String = "Action"
)

class HeliumPanelAdapter(
    private val items: MutableList<PanelRowItem>,
    private val onClick: (PanelRowItem) -> Unit,
    private val onToggle: ((PanelRowItem, Boolean) -> Unit)? = null,
    private val onSecondaryClick: ((PanelRowItem) -> Unit)? = null
) : RecyclerView.Adapter<HeliumPanelAdapter.ViewHolder>() {

    inner class ViewHolder(val binding: ItemBrowserEntryBinding) :
        RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemBrowserEntryBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = items[position]
        with(holder.binding) {
            tvItemTitle.text = item.title
            tvItemSubtitle.text = item.subtitle

            root.setOnClickListener { onClick(item) }

            if (item.hasSwitch) {
                switchItemToggle.visibility = View.VISIBLE
                switchItemToggle.setOnCheckedChangeListener(null)
                switchItemToggle.isChecked = item.isChecked
                switchItemToggle.setOnCheckedChangeListener { _, checked ->
                    item.isChecked = checked
                    onToggle?.invoke(item, checked)
                }
            } else {
                switchItemToggle.visibility = View.GONE
            }

            if (item.secondaryIconRes != null) {
                btnItemSecondary.visibility = View.VISIBLE
                btnItemSecondary.setImageResource(item.secondaryIconRes)
                btnItemSecondary.contentDescription = item.secondaryContentDesc
                btnItemSecondary.setOnClickListener { onSecondaryClick?.invoke(item) }
            } else {
                btnItemSecondary.visibility = View.GONE
            }
        }
    }

    override fun getItemCount(): Int = items.size

    fun replaceItems(newItems: List<PanelRowItem>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    fun removeById(id: String) {
        val idx = items.indexOfFirst { it.id == id }
        if (idx >= 0) {
            items.removeAt(idx)
            notifyItemRemoved(idx)
        }
    }
}
