package com.example.ui

import android.content.res.ColorStateList
import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.databinding.ItemSearchSuggestionBinding
import com.google.android.material.color.MaterialColors

enum class SuggestionType {
    QUERY,
    URL,
    HISTORY,
    BOOKMARK,
    BANG,
    CLIPBOARD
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
) : ListAdapter<OmniboxSuggestion, SearchSuggestionAdapter.ViewHolder>(DIFF_CALLBACK) {

    private var activeQuery: String = ""

    fun submitSuggestions(newItems: List<OmniboxSuggestion>, query: String = "") {
        activeQuery = query.trim()
        submitList(newItems)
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
        val item = getItem(position)
        val root = holder.binding.root
        val ctx = root.context

        val colorOnSurface = MaterialColors.getColor(
            root,
            com.google.android.material.R.attr.colorOnSurface,
            ContextCompat.getColor(ctx, R.color.helium_text_primary)
        )
        val colorOnSurfaceVar = MaterialColors.getColor(
            root,
            com.google.android.material.R.attr.colorOnSurfaceVariant,
            ContextCompat.getColor(ctx, R.color.helium_text_secondary)
        )
        val colorPrimary = MaterialColors.getColor(
            root,
            com.google.android.material.R.attr.colorPrimary,
            ContextCompat.getColor(ctx, R.color.helium_blue_light)
        )
        val colorPrimaryContainer = MaterialColors.getColor(
            root,
            com.google.android.material.R.attr.colorPrimaryContainer,
            ContextCompat.getColor(ctx, R.color.helium_omnibox_bg)
        )
        val colorOnPrimaryContainer = MaterialColors.getColor(
            root,
            com.google.android.material.R.attr.colorOnPrimaryContainer,
            colorPrimary
        )
        val colorSurfaceContainerHigh = MaterialColors.getColor(
            root,
            com.google.android.material.R.attr.colorSurfaceContainerHigh,
            ContextCompat.getColor(ctx, R.color.helium_omnibox_bg)
        )
        val colorTertiary = MaterialColors.getColor(
            root,
            com.google.android.material.R.attr.colorTertiary,
            ContextCompat.getColor(ctx, R.color.helium_amber)
        )
        val colorTertiaryContainer = MaterialColors.getColor(
            root,
            com.google.android.material.R.attr.colorTertiaryContainer,
            colorSurfaceContainerHigh
        )
        val colorOnTertiaryContainer = MaterialColors.getColor(
            root,
            com.google.android.material.R.attr.colorOnTertiaryContainer,
            colorTertiary
        )

        // Highlight matching substring for crisp Chromium-style scannability
        holder.binding.tvSuggestionText.text = highlightMatch(
            text = item.title,
            query = if (item.type == SuggestionType.CLIPBOARD) "" else activeQuery,
            matchColor = colorOnSurface,
            baseColor = if (item.type == SuggestionType.URL || item.type == SuggestionType.CLIPBOARD) colorPrimary else colorOnSurface
        )

        if (!item.subtitle.isNullOrBlank()) {
            holder.binding.tvSuggestionSubtitle.text = item.subtitle
            holder.binding.tvSuggestionSubtitle.visibility = View.VISIBLE
        } else {
            holder.binding.tvSuggestionSubtitle.visibility = View.GONE
        }

        val (iconRes, iconTint, containerTint) = when (item.type) {
            SuggestionType.HISTORY -> Triple(R.drawable.ic_history, colorOnSurfaceVar, colorSurfaceContainerHigh)
            SuggestionType.BOOKMARK -> Triple(R.drawable.ic_star_filled, colorOnPrimaryContainer, colorPrimaryContainer)
            SuggestionType.URL -> Triple(R.drawable.ic_globe, colorOnPrimaryContainer, colorPrimaryContainer)
            SuggestionType.BANG -> Triple(R.drawable.ic_code, colorOnTertiaryContainer, colorTertiaryContainer)
            SuggestionType.CLIPBOARD -> Triple(R.drawable.ic_content_paste, colorOnPrimaryContainer, colorPrimaryContainer)
            SuggestionType.QUERY -> Triple(R.drawable.ic_search, colorOnSurfaceVar, colorSurfaceContainerHigh)
        }
        holder.binding.ivSuggestionIcon.setImageResource(iconRes)
        holder.binding.ivSuggestionIcon.setColorFilter(iconTint)
        holder.binding.suggestionIconContainer.backgroundTintList = ColorStateList.valueOf(containerTint)

        val showFill = item.type != SuggestionType.CLIPBOARD
        holder.binding.btnSuggestionFill.visibility = if (showFill) View.VISIBLE else View.GONE

        root.setOnClickListener { onSelect(item) }
        holder.binding.btnSuggestionFill.setOnClickListener { onFill(item) }
    }

    private fun highlightMatch(
        text: String,
        query: String,
        matchColor: Int,
        baseColor: Int
    ): CharSequence {
        if (query.isEmpty() || text.isEmpty()) {
            return SpannableString(text).apply {
                setSpan(ForegroundColorSpan(baseColor), 0, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        val idx = text.lowercase().indexOf(query.lowercase())
        val spannable = SpannableString(text)
        spannable.setSpan(ForegroundColorSpan(baseColor), 0, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (idx >= 0) {
            val end = (idx + query.length).coerceAtMost(text.length)
            spannable.setSpan(StyleSpan(Typeface.BOLD), idx, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            spannable.setSpan(ForegroundColorSpan(matchColor), idx, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return spannable
    }

    class ViewHolder(val binding: ItemSearchSuggestionBinding) : RecyclerView.ViewHolder(binding.root)

    companion object {
        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<OmniboxSuggestion>() {
            override fun areItemsTheSame(oldItem: OmniboxSuggestion, newItem: OmniboxSuggestion): Boolean {
                return oldItem.type == newItem.type && oldItem.value == newItem.value && oldItem.title == newItem.title
            }

            override fun areContentsTheSame(oldItem: OmniboxSuggestion, newItem: OmniboxSuggestion): Boolean {
                return oldItem == newItem
            }
        }
    }
}
