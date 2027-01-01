package io.nekohasekai.sagernet.bg

internal enum class WifiRoute { SAME_AS_MOBILE, CUSTOM_PROFILE, DIRECT }
internal enum class ChannelMode { AGGREGATION, WIFI_ONLY, WIFI_PREFERRED, MOBILE_PREFERRED, MOBILE_ONLY }

internal data class WifiIdentity(val ssid: String = "", val bssid: String = "") {
    val known get() = ssid.isNotBlank() && !ssid.equals("<unknown ssid>", true)
    val hasMac get() = validMac(bssid)
}

internal fun validMac(value: String) =
    Regex("(?i)[0-9a-f]{2}(:[0-9a-f]{2}){5}").matches(value) &&
        value.lowercase() !in setOf("02:00:00:00:00:00", "00:00:00:00:00:00", "ff:ff:ff:ff:ff:ff")

internal data class WifiPolicy(
    val id: String = "default",
    val name: String = "",
    val ssid: String = "",
    val macs: Set<String> = emptySet(),
    val enabled: Boolean = true,
    val route: WifiRoute = WifiRoute.SAME_AS_MOBILE,
    val profile: Long = 0,
    val mode: ChannelMode = ChannelMode.AGGREGATION,
    val hot: Boolean = true,
    val blockLoss: Boolean = false,
    val seconds: Int = 10,
    val trusted: Boolean = false,
    val balance: BalanceSettings? = null,
    val global: BalanceSettings = BalanceSettings(),
) {
    val default get() = id == "default"
    val primary get() = when (mode) {
        ChannelMode.WIFI_PREFERRED -> 0
        ChannelMode.MOBILE_PREFERRED -> 1
        else -> -1
    }
}

internal fun matchWifi(rules: List<WifiPolicy>, identity: WifiIdentity): WifiPolicy {
    val fallback = rules.singleOrNull { it.default && it.enabled && it.route != WifiRoute.DIRECT } ?: WifiPolicy()
    if (!identity.known) return fallback
    val matches = rules.filter { !it.default && it.enabled && it.ssid == identity.ssid }
    if (!identity.hasMac && matches.any { it.macs.isNotEmpty() }) return fallback
    val specific = matches.filter { identity.hasMac && it.macs.any { mac -> mac.equals(identity.bssid, true) } }
    val candidates = specific.ifEmpty { matches.filter { it.macs.isEmpty() } }
    val rule = candidates.singleOrNull() ?: return fallback
    if (rule.route == WifiRoute.DIRECT && (!rule.trusted || !identity.hasMac)) return fallback
    return rule
}

internal fun WifiPolicy.forAssociation(connected: Boolean): WifiPolicy =
    if (!connected && mode == ChannelMode.WIFI_ONLY && !blockLoss) copy(mode = ChannelMode.MOBILE_ONLY)
    else this

internal data class Plan(val wifi: Boolean, val mobile: Boolean, val prefer: Int = -1)

internal class ChannelPolicy {
    private var last: WifiPolicy? = null
    private var recoveredAt = -1L
    private var failedOver = false

    fun decide(rule: WifiPolicy, wifi: Boolean, mobile: Boolean, now: Long): Plan {
        if (rule != last) {
            // Changing distribution settings must not restart failback.
            val previous = last
            if (previous == null || previous.copy(balance = rule.balance, global = rule.global) != rule) {
                recoveredAt = -1
                failedOver = false
            }
            last = rule
        }
        when (rule.mode) {
            ChannelMode.AGGREGATION -> return Plan(true, true)
            ChannelMode.WIFI_ONLY -> return Plan(true, false)
            ChannelMode.MOBILE_ONLY -> return Plan(false, true)
            else -> Unit
        }
        val primary = rule.primary
        val ready = if (primary == 0) wifi else mobile
        val backup = if (primary == 0) mobile else wifi
        if (!ready) {
            recoveredAt = -1
            if (backup) failedOver = true
        } else {
            if (recoveredAt < 0) recoveredAt = now
            if (!backup || now - recoveredAt >= rule.seconds * 1000L) failedOver = false
        }
        val hold = rule.hot || !ready || failedOver
        return Plan(primary == 0 || hold, primary == 1 || hold, if (failedOver) 1-primary else primary)
    }
}
