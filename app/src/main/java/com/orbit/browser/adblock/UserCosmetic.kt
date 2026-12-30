package com.orbit.browser.adblock

/**
 * Cosmetic rules the user wrote or marked (`host##selector` in the custom rules), applied
 * straight from the rule text. The engine gets the same rules too (they are part of its
 * build), but this path does not depend on the engine: the marked element stays hidden
 * after a refresh, and while the engine is still rebuilding or could not be loaded.
 */
object UserCosmetic {

    private class Rule(val include: List<String>, val exclude: List<String>, val selector: String) {
        fun matches(host: String): Boolean {
            if (exclude.any { host == it || host.endsWith(".$it") }) return false
            return include.isEmpty() || include.any { host == it || host.endsWith(".$it") }
        }
    }

    @Volatile
    private var cachedText: String? = null

    @Volatile
    private var cachedRules: List<Rule> = emptyList()

    private fun rulesOf(text: String): List<Rule> {
        if (text == cachedText) return cachedRules
        val rules = ArrayList<Rule>()
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("!")) continue
            val i = line.indexOf("##")
            if (i < 0 || line.startsWith("#@#")) continue
            val selector = line.substring(i + 2).trim()
            // Scriptlets (`##+js(...)`) and procedural filters belong to the engine.
            if (selector.isEmpty() || selector.startsWith("+") || selector.contains(":has-text") ||
                selector.contains(":xpath") || selector.contains(":matches-") ||
                selector.contains(":upward") || selector.contains(":-abp-")
            ) continue
            val include = ArrayList<String>()
            val exclude = ArrayList<String>()
            for (d in line.substring(0, i).split(',')) {
                val domain = d.trim().lowercase()
                when {
                    domain.isEmpty() -> {}
                    domain.startsWith("~") -> exclude.add(domain.substring(1))
                    else -> include.add(domain)
                }
            }
            rules.add(Rule(include, exclude, selector))
        }
        cachedRules = rules
        cachedText = text
        return rules
    }

    /** CSS that hides what the custom rules name for [host]; empty if nothing applies. */
    fun css(customRules: String, host: String): String {
        if (customRules.isBlank() || host.isEmpty()) return ""
        val h = host.lowercase()
        val sb = StringBuilder()
        for (r in rulesOf(customRules)) {
            if (r.matches(h)) sb.append(r.selector).append("{display:none!important}\n")
        }
        return sb.toString()
    }
}
