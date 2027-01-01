package io.nekohasekai.sagernet.bg

/** Mutated under the manager lock. A handle can be re-used after onLost. */
internal class MultiPathLink<T>(val transport: Int) {
    var network: T? = null
        private set
    var generation = 0L
        private set
    var status = "missing"
    var physical = "missing"
    var up = 0L
    var down = 0L
    var active = 0L
    var lastSuccess = 0L
    var error = ""
    var failures = 0
    var retryAt = 0L
    var reconnects = 0
    var ready = false

    fun report(state: String, connections: Long, sent: Long, received: Long, now: Long) {
        active = connections
        up = maxOf(up, sent)
        down = maxOf(down, received)
        if (state == "stats") return
        val parts = state.split(':')
        if (state == "withdrawn") ready = false
        val next = if (state == "withdrawn") "checking" else parts.first()
        if (next == status) return
        status = next
        retryAt = 0
        when (status) {
            "ready" -> {
                if (!ready && lastSuccess > 0) reconnects++
                ready = true
                failures = 0
                lastSuccess = now
            }
            "fallback" -> error = parts[1]
            "retry" -> {
                ready = false
                error = parts[1]
                failures = parts[2].toInt()
                retryAt = now + parts[3].toLong() * 1000
            }
            "unsupported" -> { ready = false; error = status }
        }
    }

    fun snapshot() = listOf(status, active, up, down, physical, lastSuccess, error, failures, retryAt, reconnects).joinToString(",")

    private fun retire() {
        generation = 0
        ready = false
        active = 0
        failures = 0
        retryAt = 0
    }
    fun rotate() {
        retire()
        if (network != null) refresh()
    }

    private var sequence = 0L
    private var eligible = false
    private var blocked = false

    fun available(value: T, valid: Boolean): Boolean {
        if (value != network) {
            retire()
            blocked = false
        }
        network = value
        return capabilities(value, valid)
    }

    fun capabilities(value: T, valid: Boolean): Boolean {
        if (value != network) return false
        eligible = valid
        return refresh()
    }

    fun blocked(value: T, blocked: Boolean): Boolean {
        if (value != network) return false
        this.blocked = blocked
        return refresh()
    }

    fun lost(value: T): Boolean {
        if (value != network) return false
        clear()
        return true
    }

    fun clear() {
        network = null
        retire()
        eligible = false
        blocked = false
        physical = "missing"
        status = physical
    }

    private fun refresh(): Boolean {
        if (!eligible || blocked) {
            retire()
            status = if (blocked) "denied" else physical
        } else if (generation == 0L) {
            generation = ++sequence
            status = "checking"
        } else return false
        return true
    }
}
