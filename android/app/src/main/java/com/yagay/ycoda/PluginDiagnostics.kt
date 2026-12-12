package com.yagay.ycoda

internal object PluginDiagnostics {
    private val entries = java.util.ArrayDeque<String>()
    private val safe = Regex("[^a-zA-Z0-9._@-]")
    private fun token(value: String) = value.take(100).replace(safe, "_")
    @Synchronized fun record(plugin: String, source: String, operation: String, outcome: String) {
        if (entries.size >= 150) entries.removeFirst()
        entries.addLast(listOf(System.currentTimeMillis().toString(), token(plugin), token(source), token(operation), token(outcome)).joinToString(" "))
    }
    @Synchronized fun report(): String = entries.joinToString("\n")
}
