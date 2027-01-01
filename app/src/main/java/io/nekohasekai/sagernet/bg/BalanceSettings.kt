package io.nekohasekai.sagernet.bg

internal enum class Strategy { ROUND_ROBIN, ADAPTIVE, LOWEST_LATENCY, LEAST_CONNECTIONS, WEIGHTED }
internal enum class Preset { PERFORMANCE, BALANCED, LOW_LATENCY }

// The stable names, not the JNI wire indices, are stored in the policy file.
internal data class BalanceSettings(
    val strategy: Strategy = Strategy.ROUND_ROBIN,
    val preset: Preset = Preset.BALANCED,
    val wifi: Int = 50,
    val interval: Int = 30,
    val minimum: Int = 10,
) {
    fun encode() = listOf(strategy.name, preset.name, wifi, interval, minimum).joinToString(",")

    companion object {
        fun decode(raw: String): BalanceSettings? {
            val f = raw.split(',')
            if (f.size != 5) return null
            return runCatching {
                BalanceSettings(Strategy.valueOf(f[0]), Preset.valueOf(f[1]), f[2].toInt().coerceIn(1, 99),
                    f[3].toInt().takeIf { it in listOf(10, 30, 60) } ?: 30, f[4].toInt().coerceIn(1, 49))
            }.getOrNull()
        }
    }
}

internal fun WifiPolicy.effectiveBalance(global: BalanceSettings): BalanceSettings {
    if (mode != ChannelMode.AGGREGATION) return BalanceSettings()
    val local = balance ?: return global
    return global.copy(strategy = local.strategy, preset = local.preset, wifi = local.wifi)
}

internal fun probeText(value: Double): String =
    if (value.isFinite() && value >= 0) String.format(java.util.Locale.getDefault(), "%.2f", value) else "—"

internal class ProbeHistory {
    private val points = ArrayDeque<String>()
    private val last = arrayOf("", "")
    fun sample(channel: Int, generation: Long, count: Int, time: Long, value: Double) {
        if (generation <= 0 || count <= 0 || value <= 0 || !value.isFinite()) return
        val key = "$generation,$count,$value"
        if (last[channel] == key) return
        last[channel] = key
        while (points.size >= 256) points.removeFirst()
        points.addLast("$channel,$time,$value")
    }
    fun encode() = points.joinToString("|")
}
