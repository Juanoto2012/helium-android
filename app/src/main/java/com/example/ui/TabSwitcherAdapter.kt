package com.example.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.example.HeliumApplication
import com.example.R
import com.example.databinding.ItemTabCardBinding
import com.example.tabs.BrowserTab

class TabSwitcherAdapter(
    private val app: HeliumApplication,
    private val tabs: MutableList<BrowserTab>,
    private val onTabClick: (BrowserTab) -> Unit,
    private val onTabClose: (BrowserTab) -> Unit,
    private val onTabLongClick: (BrowserTab) -> Unit
) : RecyclerView.Adapter<TabSwitcherAdapter.ViewHolder>() {

    inner class ViewHolder(val binding: ItemTabCardBinding) :
        RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemTabCardBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val tab = tabs[position]
        val ctx = holder.itemView.context
        val isActive = tab.id == app.tabManager.activeTabId

        with(holder.binding) {
            tvTabTitle.text = tab.title.ifBlank {
                if (tab.isIncognito) "Incognito Tab" else "New Tab"
            }

            // Highlight active tab card with Chromium sky blue stroke, incognito with subtle dark slate
            val cardBg = if (tab.isIncognito) R.color.helium_omnibox_incognito else R.color.helium_menu_surface
            tabCardRoot.setCardBackgroundColor(ctx.getColor(cardBg))
            tabPreviewFrame.setBackgroundColor(
                if (tab.isIncognito) android.graphics.Color.parseColor("#1D2029") else ctx.getColor(R.color.helium_bg)
            )
            val titleColor = if (tab.isIncognito) {
                android.graphics.Color.parseColor("#E3E3E3")
            } else {
                ctx.getColor(R.color.helium_text_primary)
            }
            val subColor = if (tab.isIncognito) {
                android.graphics.Color.parseColor("#9E9E9E")
            } else {
                ctx.getColor(R.color.helium_text_secondary)
            }
            tvTabTitle.setTextColor(titleColor)
            tvTabFallbackDomain.setTextColor(subColor)
            btnTabClose.setColorFilter(subColor)

            tabCardRoot.strokeWidth = if (isActive) {
                (2 * ctx.resources.displayMetrics.density).toInt()
            } else {
                (1 * ctx.resources.displayMetrics.density).toInt()
            }
            tabCardRoot.strokeColor = ctx.getColor(
                if (isActive) R.color.helium_blue_light else R.color.helium_divider
            )

            // Real favicon resolution
            val realIcon = tab.favicon ?: if (!tab.isHomePage) app.faviconStore.loadFavicon(tab.url) else null
            if (realIcon != null) {
                ivTabFavicon.setImageBitmap(realIcon)
                ivTabFavicon.clearColorFilter()
                ivTabFallbackIcon.setImageBitmap(realIcon)
                ivTabFallbackIcon.clearColorFilter()
            } else if (tab.isIncognito && tab.isHomePage) {
                ivTabFavicon.setImageResource(R.drawable.ic_incognito)
                ivTabFavicon.setColorFilter(ctx.getColor(R.color.helium_incognito_accent))
                ivTabFallbackIcon.setImageResource(R.drawable.ic_incognito)
                ivTabFallbackIcon.setColorFilter(ctx.getColor(R.color.helium_incognito_accent))
            } else {
                ivTabFavicon.setImageResource(R.drawable.helium_logo)
                ivTabFavicon.clearColorFilter()
                ivTabFallbackIcon.setImageResource(R.drawable.helium_logo)
                ivTabFallbackIcon.clearColorFilter()
            }

            // Page thumbnail preview or clean fallback
            val thumb = tab.thumbnail
            if (thumb != null && !thumb.isRecycled && !tab.isHomePage) {
                ivTabThumbnail.visibility = View.VISIBLE
                ivTabThumbnail.setImageBitmap(thumb)
                tabFallbackPreview.visibility = View.GONE
            } else {
                ivTabThumbnail.visibility = View.GONE
                tabFallbackPreview.visibility = View.VISIBLE
                tvTabFallbackDomain.text = if (tab.isHomePage) {
                    if (tab.isIncognito) "Incognito" else "Helium"
                } else {
                    app.services.formatCleanDomain(tab.url)
                }
            }

            // Subtle custom tab group badge
            if (tab.groupName != "Main" && tab.groupName != "Incognito") {
                tvTabMetaBadge.visibility = View.VISIBLE
                tvTabMetaBadge.text = tab.groupName
            } else {
                tvTabMetaBadge.visibility = View.GONE
            }

            tabCardRoot.setOnClickListener { onTabClick(tab) }
            tabCardRoot.setOnLongClickListener {
                onTabLongClick(tab)
                true
            }
            btnTabClose.setOnClickListener { onTabClose(tab) }
        }
    }

    override fun getItemCount(): Int = tabs.size

    fun refresh(newTabs: List<BrowserTab>) {
        tabs.clear()
        tabs.addAll(newTabs)
        notifyDataSetChanged()
    }
}
