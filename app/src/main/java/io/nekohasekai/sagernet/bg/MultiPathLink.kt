package io.nekohasekai.sagernet.bg

/** Mutated under the manager lock. A handle can be re-used after onLost. */
internal class MultiPathLink<T>(val transport: Int) {
    var network: T? = null
        private set
    var generation = 0L
        private set
    var status = "missing,0,0,0"
    private var sequence = 0L
    private var validated = false
    private var blocked = false

    fun available(value: T, valid: Boolean): Boolean {
        if (value != network) {
            generation = 0
            blocked = false
        }
        network = value
        return capabilities(value, valid)
    }

    fun capabilities(value: T, valid: Boolean): Boolean {
        if (value != network) return false
        validated = valid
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
        generation = 0
        validated = false
        blocked = false
        status = "missing,0,0,0"
    }

    private fun refresh(): Boolean {
        if (!validated || blocked) {
            generation = 0
            status = if (blocked) "denied,0,0,0" else "invalid,0,0,0"
        } else if (generation == 0L) {
            generation = ++sequence
            status = "checking,0,0,0"
        } else return false
        return true
    }
}
