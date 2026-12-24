package com.example.adblock

enum class FilterFormat {
    UBLOCK,
    HOSTS,
    DOMAINS
}

data class FilterListSource(
    val id: String,
    val name: String,
    val category: String,
    val url: String,
    val fileName: String,
    val format: FilterFormat,
    val defaultEnabled: Boolean,
    val description: String
)

object FilterListCatalog {
    val ALL_SOURCES: List<FilterListSource> = listOf(
        FilterListSource(
            id = "easylist",
            name = "EasyList",
            category = "Core Ads & Trackers",
            url = "https://easylist.to/easylist/easylist.txt",
            fileName = "easylist.txt",
            format = FilterFormat.UBLOCK,
            defaultEnabled = true,
            description = "Primary international ad-blocking filter list"
        ),
        FilterListSource(
            id = "easyprivacy",
            name = "EasyPrivacy",
            category = "Core Ads & Trackers",
            url = "https://easylist.to/easylist/easyprivacy.txt",
            fileName = "easyprivacy.txt",
            format = FilterFormat.UBLOCK,
            defaultEnabled = true,
            description = "Blocks invisible trackers, analytics, and telemetry beacons"
        ),
        FilterListSource(
            id = "peter_lowe",
            name = "Peter Lowe's Ad & Tracking List",
            category = "Core Ads & Trackers",
            url = "https://pgl.yoyo.org/adservers/serverlist.php?hostformat=hosts&showintro=0&mimetype=plaintext",
            fileName = "peter_lowe.txt",
            format = FilterFormat.HOSTS,
            defaultEnabled = true,
            description = "Ultra-fast curated ad and tracker server list"
        ),
        FilterListSource(
            id = "ublock_filters",
            name = "uBlock filters – Ads",
            category = "uBlock Origin Official",
            url = "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/filters.txt",
            fileName = "ublock_filters.txt",
            format = FilterFormat.UBLOCK,
            defaultEnabled = true,
            description = "Official uBlock Origin ad filters"
        ),
        FilterListSource(
            id = "ublock_privacy",
            name = "uBlock filters – Privacy",
            category = "uBlock Origin Official",
            url = "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/privacy.txt",
            fileName = "ublock_privacy.txt",
            format = FilterFormat.UBLOCK,
            defaultEnabled = true,
            description = "Blocks trackers, telemetry, and analytics scripts"
        ),
        FilterListSource(
            id = "ublock_badware",
            name = "uBlock filters – Badware risks",
            category = "uBlock Origin Official",
            url = "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/badware.txt",
            fileName = "ublock_badware.txt",
            format = FilterFormat.UBLOCK,
            defaultEnabled = true,
            description = "Protection against malicious sites, adware, and phishing"
        ),
        FilterListSource(
            id = "ublock_quick_fixes",
            name = "uBlock filters – Quick fixes",
            category = "uBlock Origin Official",
            url = "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/quick-fixes.txt",
            fileName = "ublock_quick_fixes.txt",
            format = FilterFormat.UBLOCK,
            defaultEnabled = true,
            description = "Quick patches for broken sites and anti-adblock"
        ),
        FilterListSource(
            id = "ublock_lan_block",
            name = "Block Outsider Intrusion onto LAN",
            category = "uBlock Origin Official",
            url = "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/lan-block.txt",
            fileName = "ublock_lan_block.txt",
            format = FilterFormat.UBLOCK,
            defaultEnabled = true,
            description = "Prevents public sites from probing local network IPs"
        ),
        FilterListSource(
            id = "adguard_base",
            name = "AdGuard Base Filter",
            category = "AdGuard Mobile & Privacy",
            url = "https://filters.adtidy.org/extension/ublock/filters/2.txt",
            fileName = "adguard_base.txt",
            format = FilterFormat.UBLOCK,
            defaultEnabled = true,
            description = "Comprehensive EasyList + AdGuard desktop & mobile ad rules"
        ),
        FilterListSource(
            id = "adguard_mobile",
            name = "AdGuard Mobile Ads",
            category = "AdGuard Mobile & Privacy",
            url = "https://filters.adtidy.org/extension/ublock/filters/11.txt",
            fileName = "adguard_mobile.txt",
            format = FilterFormat.UBLOCK,
            defaultEnabled = true,
            description = "Blocks mobile web ads, sticky banners, and app-promo trackers"
        ),
        FilterListSource(
            id = "adguard_tracking",
            name = "AdGuard Tracking Protection",
            category = "AdGuard Mobile & Privacy",
            url = "https://filters.adtidy.org/extension/ublock/filters/3.txt",
            fileName = "adguard_tracking.txt",
            format = FilterFormat.UBLOCK,
            defaultEnabled = true,
            description = "Deep tracker, session replay, and mobile telemetry blocking"
        ),
        FilterListSource(
            id = "dan_pollock_zero",
            name = "Dan Pollock's Hosts (0.0.0.0)",
            category = "Dan Pollock (someonewhocares.org)",
            url = "https://someonewhocares.org/hosts/zero/hosts",
            fileName = "dan_pollock_zero.txt",
            format = FilterFormat.HOSTS,
            defaultEnabled = true,
            description = "Optimized 0.0.0.0 hosts list from someonewhocares.org"
        ),
        FilterListSource(
            id = "dan_pollock_classic",
            name = "Dan Pollock's Hosts (127.0.0.1)",
            category = "Dan Pollock (someonewhocares.org)",
            url = "https://someonewhocares.org/hosts/hosts",
            fileName = "dan_pollock_classic.txt",
            format = FilterFormat.HOSTS,
            defaultEnabled = false,
            description = "Classic 127.0.0.1 format from someonewhocares.org"
        ),
        FilterListSource(
            id = "hagezi_light",
            name = "HaGeZi Multi Light",
            category = "WebView Optimized Hosts/Domains",
            url = "https://cdn.jsdelivr.net/gh/hagezi/dns-blocklists@latest/domains/light.txt",
            fileName = "hagezi_light.txt",
            format = FilterFormat.DOMAINS,
            defaultEnabled = true,
            description = "Lightweight high-coverage domain blocklist (low RAM)"
        ),
        FilterListSource(
            id = "hagezi_normal",
            name = "HaGeZi Multi Normal",
            category = "WebView Optimized Hosts/Domains",
            url = "https://cdn.jsdelivr.net/gh/hagezi/dns-blocklists@latest/domains/multi.txt",
            fileName = "hagezi_normal.txt",
            format = FilterFormat.DOMAINS,
            defaultEnabled = false,
            description = "Balanced ad, tracker, telemetry, and badware protection"
        ),
        FilterListSource(
            id = "hagezi_pro",
            name = "HaGeZi Multi PRO",
            category = "WebView Optimized Hosts/Domains",
            url = "https://cdn.jsdelivr.net/gh/hagezi/dns-blocklists@latest/domains/pro.txt",
            fileName = "hagezi_pro.txt",
            format = FilterFormat.DOMAINS,
            defaultEnabled = false,
            description = "Aggressive EasyList + EasyPrivacy + uBlock domain set"
        ),
        FilterListSource(
            id = "oisd_small",
            name = "OISD Small Blocklist",
            category = "WebView Optimized Hosts/Domains",
            url = "https://small.oisd.nl/domainswild2",
            fileName = "oisd_small.txt",
            format = FilterFormat.DOMAINS,
            defaultEnabled = true,
            description = "Curated anti-ad and anti-tracker list tuned for zero breakage"
        ),
        FilterListSource(
            id = "stevenblack_hosts",
            name = "StevenBlack Unified Hosts",
            category = "WebView Optimized Hosts/Domains",
            url = "https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts",
            fileName = "stevenblack_hosts.txt",
            format = FilterFormat.HOSTS,
            defaultEnabled = false,
            description = "Combines AdAway, Dan Pollock, MVPS, and Peter Lowe"
        ),
        FilterListSource(
            id = "nocoin",
            name = "NoCoin Crypto Miner Filter",
            category = "Security & Miners",
            url = "https://raw.githubusercontent.com/hoshsadiq/adblock-nocoin-list/master/hosts.txt",
            fileName = "nocoin.txt",
            format = FilterFormat.HOSTS,
            defaultEnabled = true,
            description = "Blocks browser-based cryptocurrency miners"
        )
    )
}
