package io.nekohasekai.sagernet.bg

import org.json.JSONObject

internal fun channelMetrics(policy: JSONObject, index: Int, generation: Long): JSONObject? {
    if (index !in 0..1) return null
    val q = policy.optJSONObject("balance")?.optJSONArray("Channels")?.optJSONObject(index) ?: return null
    if (q.has("Generation") && q.optLong("Generation",-1) != generation) return null
    return q
}

internal fun baselinePhase(m: JSONObject): Int {
    val count = m.optJSONArray("Counts")?.optInt(0) ?: 0
    return when {
        m.optBoolean("BaselineExpired") -> 3
        count<=0 -> 0
        count<3 -> 1
        m.optInt("State")==0 -> 4
        else -> 2
    }
}
