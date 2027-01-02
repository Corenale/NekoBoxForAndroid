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
    val flags: Int = 15,
    val preference: Int = 0,
    val history: Boolean = true,
    val limiter: RateSettings = RateSettings(),
) {
    fun encode() = listOf(strategy.name, preset.name, wifi, interval, minimum, flags, preference, history, limiter.encode()).joinToString(",")

    companion object {
        fun decode(raw: String): BalanceSettings? {
            val f = raw.split(',')
            if (f.size !in listOf(5,8,9)) return null
            return runCatching {
                BalanceSettings(Strategy.valueOf(f[0]), Preset.valueOf(f[1]), f[2].toInt().coerceIn(1, 99),
                    f[3].toInt().takeIf { it in listOf(10, 30, 60) } ?: 30, f[4].toInt().coerceIn(1, 49),
                    f.getOrNull(5)?.toInt()?.coerceIn(0,15) ?: 15,
                    f.getOrNull(6)?.toInt()?.coerceIn(0,3) ?: 0,
                    f.getOrNull(7)?.toBooleanStrict() ?: true, f.getOrNull(8)?.let { RateSettings.decode(it) } ?: RateSettings())
            }.getOrNull()
        }
    }
}

internal fun WifiPolicy.effectiveBalance(global: BalanceSettings): BalanceSettings {
    if (mode != ChannelMode.AGGREGATION) return global.copy(strategy = Strategy.ROUND_ROBIN)
    val local = balance ?: return global
    return global.copy(strategy = local.strategy, preset = local.preset, wifi = local.wifi)
}

internal fun probeText(value: Double): String =
    if (value.isFinite() && value >= 0) String.format(java.util.Locale.getDefault(), "%.2f", value) else "—"

internal class ProbeHistory {
    private val points = ArrayDeque<String>()
    private val last = arrayOf("", "")
    fun clear() { points.clear(); last.fill("") }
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

internal data class RateSettings(
    val mode: Int = 0, val preset: Int = 1,
    val down: Boolean = false, val up: Boolean = true,
    val rates: List<String> = List(6) { "0" },
) {
    fun enabled(i: Int) = if (i%2==0) down else up
    fun valid(i: Int) = rates[i].toDoubleOrNull()?.let { it == 0.0 || it in .001..100000.0 } == true
    val valid get() = mode == 0 || (down || up) && (mode == 2 || rates.indices.all { !enabled(it) || valid(it) })
    fun encode() = (listOf(mode,preset,down,up) + rates).joinToString(":")
    fun wire(): String {
        val values = rates.indices.map { if (valid(it)) rates[it].toDouble() else 0.0 }
        return """{"Mode":$mode,"Preset":$preset,"Directions":[$down,$up],"Rates":$values}"""
    }
    companion object {
        fun decode(raw: String): RateSettings {
            val a = raw.split(':')
            require(a.size == 10 && a[0] in listOf("0","1","2") && a[1] in listOf("0","1","2"))
            return RateSettings(a[0].toInt(),a[1].toInt(),a[2].toBooleanStrict(),a[3].toBooleanStrict(),a.drop(4))
        }
    }
}
