package io.nekohasekai.sagernet.utils

/** Only emit fixed categories. Arbitrary exception text, multiline config,
 * plugin output and encoded credentials cannot safely be tokenized. */
internal object DiagnosticExport {
    private const val hidden = "[REDACTED]"
    private val causes = listOf(
        "no validated VPN channel", "multipath pending request limit reached",
        "context deadline exceeded", "context canceled", "connection refused",
        "network is unreachable", "connection reset", "i/o timeout",
        "no such host", "certificate verify failed", "permission denied",
        "fatal exception", "outofmemoryerror", "panic", "error", "warn",
    )

    fun settings(enabled: Boolean, startup: Int, recovery: Int): String =
        "enableMultiPath=$enabled\nmpStartup=$startup\nmpRecovery=$recovery\nOther settings: $hidden"

    fun monitoring(raw: String): String {
        val numbers = raw.split(',')
        if (numbers.size != 20 || numbers.any { it.toLongOrNull() == null }) return ""
        return "MultiPath 3.1 strategy,preset,interval,2x(ready,meanMs,jitterMs,weight,failures,congestionMs),pending,resumed,startTimeout,recoveryTimeout,limit\n" +
            numbers.joinToString(",") { it.toLong().toString() } + "\n"
    }

    fun summarize(lines: Sequence<String>): String {
        val counts = IntArray(causes.size)
        var total = 0
        for (line in lines) {
            total++
            val index = causes.indexOfFirst { line.contains(it, ignoreCase = true) }
            if (index >= 0) counts[index]++
        }
        return buildString {
            appendLine("$total lines $hidden")
            counts.forEachIndexed { i, count -> if (count > 0) appendLine("${causes[i]}: $count") }
        }
    }
}
