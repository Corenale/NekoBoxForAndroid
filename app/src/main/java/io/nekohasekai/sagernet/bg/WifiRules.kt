package io.nekohasekai.sagernet.bg

import java.io.FileOutputStream
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.fmt.buildConfig
import io.nekohasekai.sagernet.fmt.KryoConverters
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal object WifiRules {
    private val file get() = File(SagerNet.application.noBackupFilesDir, "multipath-wifi-v1.json")

    fun identity(): WifiIdentity = runCatching {
        val value = SagerNet.application.nativeInterface.wifiState()
        WifiIdentity(value.substringBeforeLast(','), value.substringAfterLast(',').lowercase())
    }.getOrDefault(WifiIdentity())

    fun read(): List<WifiPolicy> {
        if (!file.exists()) return listOf(WifiPolicy())
        val array = JSONArray(file.readText())
        return List(array.length()) { i ->
            val o = array.getJSONObject(i)
            WifiPolicy(o.getString("id"), o.getString("name"), o.getString("ssid"),
                o.getString("macs").split(',').filter(String::isNotEmpty).toSet(), o.getBoolean("enabled"),
                WifiRoute.valueOf(o.getString("route")), o.getLong("profile"),
                ChannelMode.valueOf(o.getString("mode")), o.getBoolean("hot"), o.getBoolean("blockLoss"),
                o.getInt("seconds").coerceIn(0, 600), o.optBoolean("trusted", false))
        }
    }

    @Synchronized
    fun save(rules: List<WifiPolicy>) {
        require(rules.count { it.default } == 1 && rules.map { it.id }.distinct().size == rules.size)
        val array = JSONArray()
        rules.forEach { r ->
            require(r.route != WifiRoute.DIRECT || (!r.default && r.trusted && r.ssid.isNotBlank()))
            array.put(JSONObject().put("id",r.id).put("name",r.name).put("ssid",r.ssid)
                .put("macs",r.macs.joinToString(",")).put("enabled",r.enabled).put("route",r.route.name)
                .put("profile",r.profile).put("mode",r.mode.name).put("hot",r.hot)
                .put("blockLoss",r.blockLoss).put("seconds",r.seconds).put("trusted",r.trusted))
        }
        // Publish a complete snapshot across the UI and VPN processes, even
        // on versions where AtomicFile writes directly to the base file.
        val temp = File(file.parentFile, file.name + ".new")
        FileOutputStream(temp).use {
            it.write(array.toString().toByteArray())
            it.fd.sync()
        }
        android.system.Os.rename(temp.path, file.path)
    }
}

internal fun ProxyEntity.mpCompatible() = type in listOf(ProxyEntity.TYPE_SS, ProxyEntity.TYPE_VMESS,
    ProxyEntity.TYPE_TROJAN, ProxyEntity.TYPE_ANYTLS, ProxyEntity.TYPE_TUIC) ||
    (type == ProxyEntity.TYPE_HYSTERIA && hysteriaBean?.protocolVersion == 2)

// Never use displayName's server-address fallback in the policy UI.
internal fun ProxyEntity.mpName() = requireBean().name.orEmpty().ifBlank { "${displayType()} #$id" }

internal class WifiProfile {
    private var lastId = 0L
    private var lastBean = byteArrayOf()
    private var outbound = ""

    fun load(profile: ProxyEntity?): String {
        if (profile == null || !profile.mpCompatible()) return "blocked"
        val id = profile.id
        val bytes = KryoConverters.serialize(profile.requireBean())
        if (lastId == id && bytes.contentEquals(lastBean)) return outbound
        val config = buildConfig(profile, forTest = true, showSubscriptionRoutingUnavailable = false)
        val tag = config.profileTagMap[id] ?: return "blocked"
        val items = JSONObject(config.config).getJSONArray("outbounds")
        val item = (0 until items.length()).map { items.getJSONObject(it) }.singleOrNull { it.optString("tag") == tag }
            ?: return "blocked"
        lastBean = bytes
        lastId = id
        outbound = item.toString()
        return outbound
    }
}
