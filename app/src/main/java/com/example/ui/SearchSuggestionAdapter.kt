package com.example.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.example.databinding.ItemSearchSuggestionBinding

class SearchSuggestionAdapter(
    private val onSelect: (String) -> Unit,
    private val onFill: (String) -> Unit
) : RecyclerView.Adapter<SearchSuggestionAdapter.ViewHolder>() {

    private val items = mutableListOf<String>()

    fun submitList(newItems: List<String>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemSearchSuggestionBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val query = items[position]
        holder.binding.tvSuggestionText.text = query
        holder.binding.root.setOnClickListener { onSelect(query) }
        holder.binding.btnSuggestionFill.setOnClickListener { onFill(query) }
    }

    override fun getItemCount(): Int = items.size

    class ViewHolder(val binding: ItemSearchSuggestionBinding) : RecyclerView.ViewHolder(binding.root)
}
