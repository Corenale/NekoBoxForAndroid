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
    val file get() = File(SagerNet.application.noBackupFilesDir, "multipath-wifi-v1.json")

    fun identity(): WifiIdentity = runCatching {
        val value = SagerNet.application.nativeInterface.wifiState()
        WifiIdentity(value.substringBeforeLast(','), value.substringAfterLast(',').lowercase())
    }.getOrDefault(WifiIdentity())

    fun read(): List<WifiPolicy> {
        if (!file.exists()) return listOf(WifiPolicy())
        return decode(file.readText())
    }

    // The writer always replaces the file. Holding the opened inode prevents
    // reuse between checks, even on filesystems with coarse timestamps.
    class Reader : AutoCloseable {
        private var stream: java.io.FileInputStream? = null
        private var cached = listOf(WifiPolicy())

        @Synchronized
        fun read(): List<WifiPolicy> {
            if (!file.exists()) {
                close()
                return listOf(WifiPolicy())
            }
            val opened = stream
            if (opened != null && android.system.Os.fstat(opened.fd).st_ino == android.system.Os.stat(file.path).st_ino) return cached
            close()
            val next = file.inputStream()
            try {
                cached = decode(next.readBytes().toString(Charsets.UTF_8))
                stream = next
                return cached
            } catch (e: Exception) {
                next.close()
                throw e
            }
        }

        @Synchronized
        override fun close() {
            stream?.close()
            stream = null
        }
    }

    private fun decode(raw: String): List<WifiPolicy> {
        val array = JSONArray(raw)
        return List(array.length()) { i ->
            val o = array.getJSONObject(i)
            WifiPolicy(o.getString("id"), o.getString("name"), o.getString("ssid"),
                o.getString("macs").split(',').filter(String::isNotEmpty).toSet(), o.getBoolean("enabled"),
                WifiRoute.valueOf(o.getString("route")), o.getLong("profile"),
                ChannelMode.valueOf(o.getString("mode")), o.getBoolean("hot"), o.getBoolean("blockLoss"),
                o.getInt("seconds").coerceIn(0, 600), o.optBoolean("trusted", false),
                BalanceSettings.decode(o.optString("balance")),
                BalanceSettings.decode(o.optString("globalBalance")) ?: BalanceSettings())
        }
    }

    @Synchronized
    fun setGlobal(value: BalanceSettings) {
        save(read().map { if (it.default) it.copy(global = value) else it })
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
                .put("blockLoss",r.blockLoss).put("seconds",r.seconds).put("trusted",r.trusted)
                .put("balance", r.balance?.encode())
                .put("globalBalance", if (r.default) r.global.encode() else null))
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
