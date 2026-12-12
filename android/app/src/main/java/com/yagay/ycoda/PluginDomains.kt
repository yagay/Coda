package com.yagay.ycoda

import java.util.Locale

/** Matches Coda's manifest host rules; transport and net permission checks remain in PluginHost. */
internal object PluginDomains {
    private val pattern = Regex("(?:\\*\\.)?[a-zA-Z0-9.-]+")
    fun valid(rule: String): Boolean = rule == "*" || pattern.matches(rule)

    fun allows(rules: List<String>, host: String): Boolean {
        val normalized = host.lowercase(Locale.ROOT)
        return rules.any { rule ->
            val value = rule.lowercase(Locale.ROOT)
            when {
                value == "*" -> true
                value.startsWith("*.") -> {
                    val base = value.substring(2)
                    normalized == base || normalized.endsWith(".$base")
                }
                else -> normalized == value
            }
        }
    }
}
