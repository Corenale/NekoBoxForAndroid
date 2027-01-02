package io.nekohasekai.sagernet.bg

internal val historyWindows = listOf(15,30,60,360,720,1440)
internal fun fittedSpan(requested: Int, end: Long, first: Long?, fit: Boolean) =
    if (!fit || first == null) requested else (end-first+1).coerceIn(2L, requested.toLong()).toInt()

internal data class Reading(
    val down: Long, val up: Long, val ready: Boolean, val failures: Int,
    val weight: Int?, val congested: Boolean?, val probe: Pair<Long, Int>,
    val latency: Double?, val jitter: Double?
)

// Counters span the preceding interval. For state durations use the previous
// observation. Skip long sampling gaps rather than extrapolating across sleep.
internal class NetworkHistory {
    private class Minute(val id: Long) : Cloneable {
        fun copyMinute() = super.clone() as Minute
        var down = 0L
        var up = 0L
        var elapsed = 0L
        var available = 0L
        var congestion = 0L
        var monitored = 0L
        var weighted = 0L
        var weights = 0L
        var transitions = 0
        var failures = 0
        var peak = -1.0
        var count = 0
        var sum = 0.0
        var low = Double.MAX_VALUE
        var high = 0.0
        var jitter = 0.0
        var jitterCount = 0

        fun encode() = listOf(id, down, up, elapsed, available, congestion, monitored,
            weights, weighted, failures, peak.toInt(), count, sum.toLong(),
            if (count > 0) low.toInt() else -1, high.toInt(), jitter.toLong(), jitterCount, transitions).joinToString(",")
    }

    private val ring = arrayOfNulls<Minute>(1440)
    private var last = -1L
    private var old: Reading? = null
    var congestionMillis = 0L
        private set

    fun clear() {
        ring.fill(null)
        old = null
        last = -1
        congestionMillis = 0
    }

    fun sample(now: Long, r: Reading) {
        val a = old
        var t = last
        if (now <= t) return
        old = r
        last = now
        val dt = now - t
        if (a == null || dt > 5000) return
        val down = (r.down - a.down).coerceAtLeast(0)
        val up = (r.up - a.up).coerceAtLeast(0)
        while (t < now) {
            val id = t / 60000
            val slot = (id % ring.size).toInt()
            val m = ring[slot]?.takeIf { it.id == id } ?: Minute(id).also { ring[slot] = it }
            val end = minOf(now, (id + 1) * 60000)
            val ms = end - t
            fun portion(bytes: Long) = if (ms == dt) bytes else if (end == now)
                bytes - bytes * (dt-ms) / dt else bytes * ms / dt
            m.down += portion(down)
            m.up += portion(up)
            m.elapsed += ms
            if (a.ready) m.available += ms
            if (a.congested != null) {
                m.monitored += ms
                if (a.congested) { m.congestion += ms; congestionMillis += ms }
            }
            a.weight?.let { m.weights += it * ms; m.weighted += ms }
            if (dt >= 500 && down+up >= 4096) m.peak = maxOf(m.peak, (down+up)*8.0/dt)
            if (end == now) {
                if (r.ready != a.ready) m.transitions = m.transitions or (if (r.ready) 2 else 1)
                if (r.congested != null && a.congested != null && r.congested != a.congested)
                    m.transitions = m.transitions or (if (r.congested) 4 else 8)
                m.failures += (r.failures-a.failures).coerceAtLeast(0)
                if (a.probe != r.probe && r.latency != null) {
                    m.count++
                    m.sum += r.latency
                    m.low = minOf(m.low, r.latency)
                    m.high = maxOf(m.high, r.latency)
                    r.jitter?.let { m.jitter += it; m.jitterCount++ }
                }
            }
            t = end
        }
    }

    fun encode(now: Long, hours: Int) = window(now,hours*60)()

    // Capture primitive counters under the manager lock, format after releasing it.
    fun window(now: Long, minutes: Int): () -> String {
        val end = now / 60000
        val rows = (end-minutes.coerceIn(1,1440)+1..end).mapNotNull { id ->
            if (id < 0) null else ring[(id%ring.size).toInt()]?.takeIf { it.id == id }?.copyMinute()
        }
        return { rows.joinToString("|") { it.encode() } }
    }
}
