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
            id = "ublock_filters",
            name = "uBlock filters – Ads",
            category = "uBlock Origin Official",
            url = "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/filters.txt",
            fileName = "ublock_filters.txt",
            format = FilterFormat.UBLOCK,
            defaultEnabled = true,
            description = "Filtros base de anuncios oficiales de uBlock Origin"
        ),
        FilterListSource(
            id = "ublock_privacy",
            name = "uBlock filters – Privacy",
            category = "uBlock Origin Official",
            url = "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/privacy.txt",
            fileName = "ublock_privacy.txt",
            format = FilterFormat.UBLOCK,
            defaultEnabled = true,
            description = "Bloqueo de rastreadores, telemetría y scripts de analítica"
        ),
        FilterListSource(
            id = "ublock_badware",
            name = "uBlock filters – Badware risks",
            category = "uBlock Origin Official",
            url = "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/badware.txt",
            fileName = "ublock_badware.txt",
            format = FilterFormat.UBLOCK,
            defaultEnabled = true,
            description = "Protección contra sitios maliciosos, adware y phishing"
        ),
        FilterListSource(
            id = "ublock_quick_fixes",
            name = "uBlock filters – Quick fixes",
            category = "uBlock Origin Official",
            url = "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/quick-fixes.txt",
            fileName = "ublock_quick_fixes.txt",
            format = FilterFormat.UBLOCK,
            defaultEnabled = true,
            description = "Parches rápidos para webs rotas o anti-adblock"
        ),
        FilterListSource(
            id = "ublock_lan_block",
            name = "Block Outsider Intrusion onto LAN",
            category = "uBlock Origin Official",
            url = "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/lan-block.txt",
            fileName = "ublock_lan_block.txt",
            format = FilterFormat.UBLOCK,
            defaultEnabled = true,
            description = "Impide que webs públicas escaneen puertos o IPs de tu red local"
        ),
        FilterListSource(
            id = "dan_pollock_zero",
            name = "Dan Pollock's Hosts (0.0.0.0)",
            category = "Dan Pollock (someonewhocares.org)",
            url = "https://someonewhocares.org/hosts/zero/hosts",
            fileName = "dan_pollock_zero.txt",
            format = FilterFormat.HOSTS,
            defaultEnabled = true,
            description = "Lista Hosts optimizada con 0.0.0.0 de someonewhocares.org"
        ),
        FilterListSource(
            id = "dan_pollock_classic",
            name = "Dan Pollock's Hosts (127.0.0.1)",
            category = "Dan Pollock (someonewhocares.org)",
            url = "https://someonewhocares.org/hosts/hosts",
            fileName = "dan_pollock_classic.txt",
            format = FilterFormat.HOSTS,
            defaultEnabled = false,
            description = "Formato clásico 127.0.0.1 de someonewhocares.org"
        ),
        FilterListSource(
            id = "hagezi_light",
            name = "HaGeZi Multi Light",
            category = "WebView Optimized Hosts/Domains",
            url = "https://cdn.jsdelivr.net/gh/hagezi/dns-blocklists@latest/domains/light.txt",
            fileName = "hagezi_light.txt",
            format = FilterFormat.DOMAINS,
            defaultEnabled = true,
            description = "Ultra ligera en solo dominios, ideal para poca RAM"
        ),
        FilterListSource(
            id = "hagezi_pro",
            name = "HaGeZi Multi PRO",
            category = "WebView Optimized Hosts/Domains",
            url = "https://cdn.jsdelivr.net/gh/hagezi/dns-blocklists@latest/domains/pro.txt",
            fileName = "hagezi_pro.txt",
            format = FilterFormat.DOMAINS,
            defaultEnabled = false,
            description = "Equivalente moderno a EasyList + EasyPrivacy + uBlock en solo dominios"
        ),
        FilterListSource(
            id = "stevenblack_hosts",
            name = "StevenBlack Unified Hosts",
            category = "WebView Optimized Hosts/Domains",
            url = "https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts",
            fileName = "stevenblack_hosts.txt",
            format = FilterFormat.HOSTS,
            defaultEnabled = false,
            description = "Combina AdAway, Dan Pollock, MVPS y Peter Lowe"
        )
    )
}
