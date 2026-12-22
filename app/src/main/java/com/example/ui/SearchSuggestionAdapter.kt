package com.example.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.databinding.ItemSearchSuggestionBinding

enum class SuggestionType {
    QUERY,
    URL,
    HISTORY,
    BOOKMARK,
    BANG
}

data class OmniboxSuggestion(
    val title: String,
    val value: String,
    val subtitle: String? = null,
    val type: SuggestionType = SuggestionType.QUERY
)

class SearchSuggestionAdapter(
    private val onSelect: (OmniboxSuggestion) -> Unit,
    private val onFill: (OmniboxSuggestion) -> Unit
) : RecyclerView.Adapter<SearchSuggestionAdapter.ViewHolder>() {

    private val items = mutableListOf<OmniboxSuggestion>()

    fun submitList(newItems: List<OmniboxSuggestion>) {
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
        val item = items[position]
        val ctx = holder.binding.root.context
        holder.binding.tvSuggestionText.text = item.title

        if (!item.subtitle.isNullOrBlank()) {
            holder.binding.tvSuggestionSubtitle.text = item.subtitle
            holder.binding.tvSuggestionSubtitle.visibility = View.VISIBLE
        } else {
            holder.binding.tvSuggestionSubtitle.visibility = View.GONE
        }

        val (iconRes, tintColorRes) = when (item.type) {
            SuggestionType.HISTORY -> R.drawable.ic_history to R.color.helium_text_secondary
            SuggestionType.BOOKMARK -> R.drawable.ic_star_filled to R.color.helium_blue_light
            SuggestionType.URL -> R.drawable.ic_globe to R.color.helium_blue_light
            SuggestionType.BANG -> R.drawable.ic_code to R.color.helium_amber
            SuggestionType.QUERY -> R.drawable.ic_search to R.color.helium_text_secondary
        }
        holder.binding.ivSuggestionIcon.setImageResource(iconRes)
        holder.binding.ivSuggestionIcon.setColorFilter(ContextCompat.getColor(ctx, tintColorRes))

        holder.binding.root.setOnClickListener { onSelect(item) }
        holder.binding.btnSuggestionFill.setOnClickListener { onFill(item) }
    }

    override fun getItemCount(): Int = items.size

    class ViewHolder(val binding: ItemSearchSuggestionBinding) : RecyclerView.ViewHolder(binding.root)
}
