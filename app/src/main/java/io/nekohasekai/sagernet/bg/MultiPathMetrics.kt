package io.nekohasekai.sagernet.bg

import java.util.Locale

internal data class MpPoint(val time: Long, val rates: List<Double>) {
    fun total(direction: Int) = rates[direction] + rates[direction + 2]
    fun encode() = "$time," + rates.joinToString(",") { it.toFloat().toString() }
}

internal fun mpShare(part: Long, total: Long) = if (total <= 0) 0.0 else part * 100.0 / total

internal fun mpMeasure(value: Double, units: List<String>, divisor: Int): String {
    var number = value.coerceAtLeast(0.0)
    var i = 0
    while (number >= divisor && i < units.lastIndex) {
        number /= divisor
        i++
    }
    return String.format(Locale.getDefault(), "%.2f %s", number, units[i])
}

// All mutations occur under the network manager lock. Byte counters are
// cumulative across network generations. Only display baselines are reset.
internal class MultiPathMetrics(val start: Long) {
    val history = ArrayDeque<MpPoint>()
    val peaks = DoubleArray(2)
    val failures = IntArray(2)
    private val available = LongArray(2)
    private val since = LongArray(2) { -1 }
    private var previous = List(4) { 0L }
    private var baseline = previous
    private var last = start
    var epoch = start
        private set

    fun transition(i: Int, now: Long, ready: Boolean, failed: Boolean) {
        if (failed) failures[i]++
        if (ready && since[i] < 0) since[i] = now
        if (!ready && since[i] >= 0) {
            available[i] += now - since[i]
            since[i] = -1
        }
    }

    fun uptime(i: Int, now: Long) = available[i] + if (since[i] < 0) 0 else now - since[i]

    fun sample(now: Long, counters: List<Long>, weights: List<Double> = emptyList()) {
        val elapsed = now - last
        if (elapsed < 900) return
        val point = MpPoint(now, counters.mapIndexed { i, bytes ->
            (bytes - previous[i]).coerceAtLeast(0) * 8.0 / elapsed // kbit/s
        } + weights)
        for (i in 0..1) peaks[i] = maxOf(peaks[i], point.total(i))
        while (history.isNotEmpty() && (history.size >= 900 || now - history.first().time > 900000)) {
            history.removeFirst()
        }
        history.addLast(point)
        previous = counters
        last = now
    }

    fun bytes(i: Int, count: Long) = (count - baseline[i]).coerceAtLeast(0)

    fun reset(now: Long, counters: List<Long>) {
        previous = counters
        baseline = counters
        epoch = now
        last = now
        history.clear()
        peaks.fill(0.0)
        failures.fill(0)
        available.fill(0)
        since.indices.filter { since[it] >= 0 }.forEach { since[it] = now }
    }
}
