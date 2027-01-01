package io.nekohasekai.sagernet.bg

internal val startupOptions = listOf(0, 3, 5, 10, 15)
internal val recoveryOptions = listOf(0, 1, 3, 5, 10)

// An absent callback is not proof of an absent Wi-Fi association.
internal fun policyPending(
    registered: Boolean, present: Boolean, capabilitiesKnown: Boolean,
    identity: WifiIdentity, rules: List<WifiPolicy>,
): Boolean {
    if (!registered) return present
    if (!capabilitiesKnown) return true
    return rules.any {
        it.enabled && !it.default && it.mode == ChannelMode.WIFI_ONLY &&
            (!identity.known || it.ssid == identity.ssid && it.macs.isNotEmpty() && !identity.hasMac)
    }
}

internal class MultiPathRecovery(private val start: Long, private val emit: (String) -> Unit) {
    private var policy = -1L
    private val ready = longArrayOf(-1, -1)
    private var first = -1L
    private var complete = -1L
    private var loss = -1L
    private var recovered = -1L
    private var counts = List(6) { 0L }
    private var expired = false
    private var waitingLogged = false

    fun resolved(now: Long) {
        if (policy < 0) {
            policy = now - start
            emit("resolved")
        }
    }

    fun update(now: Long, wifi: Boolean, mobile: Boolean, plan: Plan, snapshot: String) {
        val next = snapshot.split(',').map(String::toLong)
        if (!waitingLogged && next[5] > 0) {
            waitingLogged = true
            emit("waiting")
        }
        if (next[4] > 0 && counts[4] == 0L) emit("limit")
        if (next[2] > counts[2] || next[3] > counts[3]) {
            expired = true
            emit(if (next[2] > counts[2]) "start_timeout" else "recover_timeout")
            emit("unavailable")
        }
        counts = next
        if (wifi && ready[0] < 0) ready[0] = now - start
        if (mobile && ready[1] < 0) ready[1] = now - start
        if (wifi || mobile) {
            expired = false
            if (first < 0) {
                first = now - start
                emit("first")
            }
            if (complete < 0 && (!plan.wifi || wifi) && (!plan.mobile || mobile)) {
                complete = now - start
                emit("complete")
            }
            if (loss >= 0) {
                recovered = now - loss
                loss = -1
                emit("restored")
            }
        } else if (first >= 0 && loss < 0) {
            loss = now
            emit("recovering")
        }
    }

    fun state(online: Int, plan: Plan, blocked: Boolean, recovery: Int): String = when {
        online == 2 -> "connected"
        online == 1 -> if (plan.wifi && plan.mobile) "degraded" else "connected"
        blocked -> "blocked"
        expired -> "unavailable"
        loss >= 0 -> if (recovery == 0) "unavailable" else "recovering"
        policy < 0 -> "starting"
        else -> "checking"
    }

    fun values() = (listOf(policy, ready[0], ready[1], first, complete, recovered) + counts.take(5)).joinToString(",")
}
