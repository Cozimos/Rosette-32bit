package com.orbit.browser.adblock

/**
 * Default subscriptions. The same as uBlock Origin's "built-in" lists;
 * the engine reads the same syntax, so rule behaviour is identical.
 */
data class FilterList(
    val id: String,
    val title: String,
    val url: String,
    val defaultOn: Boolean
)

object FilterLists {

    val CATALOG: List<FilterList> = listOf(
        // --------------------- Pia's defaults (on by default) ---------------
        // Small "optimized" lists plus Brave's first-party rules: the same set Pia uses.
        FilterList(
            "adguard-easylist-opt", "EasyList (optimized)",
            "https://filters.adtidy.org/extension/ublock/filters/101_optimized.txt", true
        ),
        FilterList(
            "adguard-privacy-opt", "EasyList Privacy (optimized)",
            "https://filters.adtidy.org/extension/ublock/filters/118_optimized.txt", true
        ),
        FilterList(
            "ubo-filters-min", "uBlock filters (min)",
            "https://ublockorigin.github.io/uAssets/filters/filters.min.txt", true
        ),
        FilterList(
            "adguard-annoyance-opt", "Fanboy Annoyance (optimized)",
            "https://filters.adtidy.org/extension/ublock/filters/122_optimized.txt", true
        ),
        FilterList(
            "brave-firstparty", "Brave first-party",
            "https://raw.githubusercontent.com/brave/adblock-lists/master/brave-lists/brave-firstparty.txt", true
        ),
        FilterList(
            "fanboy-mobile", "Fanboy mobile notifications",
            "https://secure.fanboy.co.nz/fanboy-mobile-notifications.txt", true
        ),
        FilterList(
            "brave-unbreak", "Brave unbreak",
            "https://raw.githubusercontent.com/brave/adblock-lists/master/brave-lists/brave-unbreak.txt", true
        ),
        // --------------------- Global core (off by default) -----------------
        FilterList(
            "ubo-filters", "uBlock Origin - base",
            "https://ublockorigin.github.io/uAssets/filters/filters.txt", false
        ),
        FilterList(
            "ubo-badware", "uBlock Origin - badware",
            "https://ublockorigin.github.io/uAssets/filters/badware.txt", false
        ),
        FilterList(
            "ubo-privacy", "uBlock Origin - privacy",
            "https://ublockorigin.github.io/uAssets/filters/privacy.txt", false
        ),
        FilterList(
            "ubo-quick-fixes", "uBlock Origin - quick fixes",
            "https://ublockorigin.github.io/uAssets/filters/quick-fixes.txt", false
        ),
        FilterList(
            "ubo-unbreak", "uBlock Origin - unbreak",
            "https://ublockorigin.github.io/uAssets/filters/unbreak.txt", false
        ),
        FilterList(
            "easylist", "EasyList",
            "https://easylist.to/easylist/easylist.txt", false
        ),
        FilterList(
            "easyprivacy", "EasyPrivacy",
            "https://easylist.to/easylist/easyprivacy.txt", false
        ),
        FilterList(
            "peter-lowe", "Peter Lowe - ad/tracker servers",
            "https://pgl.yoyo.org/adservers/serverlist.php?hostformat=adblockplus&mimetype=plaintext", false
        ),
        // AdGuard Base and Tracking Protection are OFF by default. Both
        // largely repeat what EasyList/EasyPrivacy do but
        // quadruple the engine: the 14-list default in 2.5
        // used ~450 MB of native memory in the build (Tracking alone is 13.8 MB of text,
        // ~320 MB), and the cache grew from 11 MB to 48 MB. On a 1 GB device the build
        // process went above 1 GB and was killed by OOM. Details:
        // see `KEY_LISTS_MIGRATED_V3` in Prefs.
        FilterList(
            "adguard-base", "AdGuard - English/base",
            "https://filters.adtidy.org/extension/ublock/filters/2.txt", false
        ),
        FilterList(
            "adguard-tracking", "AdGuard - Tracking protection",
            "https://filters.adtidy.org/extension/ublock/filters/3.txt", false
        ),
        FilterList(
            "adguard-mobile", "AdGuard - Mobile ads",
            "https://filters.adtidy.org/extension/ublock/filters/11.txt", false
        ),
        FilterList(
            "adguard-annoyances", "AdGuard - Annoyances",
            "https://filters.adtidy.org/extension/ublock/filters/14.txt", false
        ),
        FilterList(
            "adguard-social", "AdGuard - Social media",
            "https://filters.adtidy.org/extension/ublock/filters/4.txt", false
        ),
        FilterList(
            "easylist-cookie", "EasyList Cookie (cookie notices)",
            "https://secure.fanboy.co.nz/fanboy-cookiemonster.txt", false
        ),
        FilterList(
            "ubo-annoyances", "uBlock Origin - annoyances",
            "https://ublockorigin.github.io/uAssets/filters/annoyances.txt", false
        ),
        FilterList(
            "fanboy-social", "Fanboy - social media buttons",
            "https://easylist.to/easylist/fanboy-social.txt", false
        ),
        FilterList(
            "fanboy-annoyance", "Fanboy - general annoyances",
            "https://secure.fanboy.co.nz/fanboy-annoyance.txt", false
        ),

        // --------------------- Regional/language-specific lists (on by default: TR/RU) ---
        FilterList(
            "adguard-turkish", "AdGuard - Turkish filters",
            "https://filters.adtidy.org/extension/ublock/filters/13.txt", false
        ),
        FilterList(
            "adguard-russian", "AdGuard - Russian filters",
            "https://filters.adtidy.org/extension/ublock/filters/1.txt", false
        ),
        FilterList(
            "ruadlist", "RU AdList (EasyList Russia)",
            "https://easylist-downloads.adblockplus.org/advblock.txt", false
        ),
        FilterList(
            "adguard-german", "AdGuard - German filters",
            "https://filters.adtidy.org/extension/ublock/filters/6.txt", false
        ),
        FilterList(
            "adguard-french", "AdGuard - French filters",
            "https://filters.adtidy.org/extension/ublock/filters/16.txt", false
        ),
        FilterList(
            "adguard-spanish-portuguese", "AdGuard - Spanish/Portuguese",
            "https://filters.adtidy.org/extension/ublock/filters/9.txt", false
        ),
        FilterList(
            "adguard-japanese", "AdGuard - Japanese filters",
            "https://filters.adtidy.org/extension/ublock/filters/7.txt", false
        ),
        FilterList(
            "adguard-dutch", "AdGuard - Dutch filters",
            "https://filters.adtidy.org/extension/ublock/filters/8.txt", false
        ),
        FilterList(
            "easylist-italy", "EasyList - Italian",
            "https://easylist-downloads.adblockplus.org/easylistitaly.txt", false
        ),
        FilterList(
            "easylist-china", "EasyList - Chinese",
            "https://easylist-downloads.adblockplus.org/easylistchina.txt", false
        ),
        FilterList(
            "easylist-poland", "EasyList - Polish",
            "https://easylist-downloads.adblockplus.org/easylistpolish.txt", false
        ),
        FilterList(
            "abpindo", "ABPindo (Indonesian)",
            "https://raw.githubusercontent.com/ABPindo/indonesianadblockrules/master/subscriptions/abpindo.txt", false
        ),
        FilterList(
            "koreanlist", "YousList (Korean)",
            "https://raw.githubusercontent.com/yous/YousList/master/youslist.txt", false
        )
    )

    /** uBlock Origin's scriptlet bundle (`##+js(...)` rules require it). */
    const val SCRIPTLETS_URL =
        "https://ublockorigin.github.io/uAssets/resources/scriptlets.js"

    fun byId(id: String): FilterList? = CATALOG.firstOrNull { it.id == id }

    val defaultIds: Set<String> get() = CATALOG.filter { it.defaultOn }.map { it.id }.toSet()

    /**
     * Lists that were turned on by default in 2.5 and force-added for everyone by the
     * `KEY_LISTS_MIGRATED_V2` migration, then withdrawn because of memory.
     */
    val withdrawnDefaults: Set<String> = setOf("adguard-base", "adguard-tracking")
}
