package io.nekohasekai.sagernet.bg

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.SystemClock
import android.os.ParcelFileDescriptor
import io.nekohasekai.sagernet.SagerNet
import libcore.MultiPathPlatform
import libcore.Libcore
import kotlinx.coroutines.channels.Channel
import io.nekohasekai.sagernet.database.DataStore
import kotlinx.coroutines.*
import io.nekohasekai.sagernet.database.AppData

/** One request per transport. Generation zero never authorizes a socket. */
internal class MultiPathNetworkManager(private val vpn: VpnService) : MultiPathPlatform, AutoCloseable {
    private val slots = listOf(
        MultiPathLink<Network>(NetworkCapabilities.TRANSPORT_WIFI),
        MultiPathLink<Network>(NetworkCapabilities.TRANSPORT_CELLULAR),
    )
    private val cm = SagerNet.connectivity
    private val metrics = MultiPathMetrics(SystemClock.elapsedRealtime())
    private val initialHosts = probeHosts()
    private val events = ArrayDeque<String>()
    private val initGeneration = LongArray(2)
    private var previous = listOf("", "")
    private val startup = DataStore.mpStartup.takeIf { it in startupOptions } ?: 5
    private val recovery = DataStore.mpRecovery.takeIf { it in recoveryOptions } ?: 3
    val signal = Libcore.newMultiPathSignal(startup, recovery)
    private val lifecycle = MultiPathRecovery(metrics.start) { event("phase $it") }
    private var applied: BalanceSettings? = null
    private val history = ProbeHistory()
    private val minutes = List(2) { NetworkHistory() }
    private val heaps = ArrayDeque<String>()
    @Volatile private var lastResource = -60000L
    private var lastReader = -10000L
    private var lastTraffic = metrics.start
    private var lastBalance = -1000L
    @Volatile var coverage = emptyList<Int>()

    private fun sampleResources() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastResource < 60000) return
        lastResource = now
        val r = runCatching { org.json.JSONObject(signal.resourceSnapshot()) }.getOrNull() ?: return
        synchronized(this) {
            while (heaps.size >= 1440) heaps.removeFirst()
            heaps.addLast(listOf(now, r.getLong("Alloc"), r.getLong("InUse"), r.getInt("Routines"), r.getInt("FD")).joinToString(","))
        }
    }

    private fun learn(now: Long, next: org.json.JSONObject) {
        val channels = next.getJSONArray("Channels")
        val prev = balanceView.optJSONArray("Channels")
        fun limits(view: org.json.JSONObject, i: Int, d: Int) =
            view.optJSONObject("Limiter")?.optJSONArray("Channels")?.optJSONArray(i)?.optJSONObject(d)
        for (i in 0..1) for (d in 0..1) {
            val new = limits(next,i,d) ?: continue
            val before = limits(balanceView,i,d)
            val oldLimit = before?.optDouble("Applied") ?: 0.0
            val limit = new.optDouble("Applied")
            if (oldLimit==0.0 && limit>0) balanceEvent("rlexcluded$i")
            if (before?.optDouble("Confidence",0.0)?.let { it>0 }==true && new.optDouble("Confidence")==0.0) balanceEvent("rlexpired$i")
            if (oldLimit!=limit && applied?.limiter?.mode==2) {
                val code = when {
                    oldLimit==0.0 -> "rlapplied"
                    limit==0.0 -> "rlreleased"
                    limit>oldLimit -> "rlraised"
                    else -> "rllowered"
                }
                balanceEvent("$code$i")
            }
        }
        if (prev != null && next.optBoolean("Saving") != balanceView.optBoolean("Saving"))
            balanceEvent(if (next.optBoolean("Saving")) "saving" else "awake")
        for (i in 0..1) {
            val c = channels.getJSONObject(i)
            val m = c.getJSONObject("Monitor")
            val old = prev?.optJSONObject(i)?.optJSONObject("Monitor")
            val state = m.getInt("State")
            if (old != null) {
                if (old.getInt("Direction") != m.getInt("Direction")) balanceEvent("direction$i")
                if (m.getInt("Category") > maxOf(1,old.getInt("Category"))) balanceEvent("loaded$i")
                if (m.getJSONArray("Counts").getInt(0) >= 3 && old.getJSONArray("Counts").getInt(0) < 3) balanceEvent("baseline$i")
                if (state != old.getInt("State")) {
                    val code = when (state) {
                        3 -> "suspect"
                        4 -> "confirmed"
                        5 -> "severe"
                        6 -> "healing"
                        1 -> if (old.getInt("State") == 6) "healed" else null
                        else -> null
                    }
                    if (code != null) balanceEvent("$code$i")
                }
                for (dir in 0..1) {
                    fun reliable(o: org.json.JSONObject) = o.getJSONArray("Rates").getJSONObject(dir).getDouble("Confidence") >= .6
                    if (reliable(old) != reliable(m)) balanceEvent("confidence$i")
                }
            }
            if (applied?.history == true) {
                val slot = slots[i]
                val count = c.getInt("Count")
                minutes[i].sample(now, Reading(slot.down, slot.up, slot.ready, metrics.failures[i],
                    c.getInt("Weight").takeIf { applied?.strategy == Strategy.ADAPTIVE && slots.any { it.ready } },
                    (state in 4..5).takeIf { state > 0 && slot.ready },
                    c.getLong("Generation") to count, c.optDouble("Last").takeIf { count > 0 },
                    c.optDouble("Jitter").takeIf { count > 1 }))
            }
        }
    }

    // Explicitly project only numeric counters. Never serialize the policy object.
    private fun summary(): String {
        val c = balanceView.optJSONArray("Channels") ?: return ""
        val config = applied ?: return ""
        val values = mutableListOf<Number>(config.strategy.ordinal, config.preset.ordinal, config.interval)
        for (i in 0..1) {
            val q = c.getJSONObject(i)
            values.addAll(listOf(if (slots[i].ready) 1 else 0, if (q.optInt("Count") > 0) q.optDouble("Mean").toLong() else -1,
                if (q.optInt("Count") > 1) q.optDouble("Jitter").toLong() else -1, q.optInt("Weight"),
                metrics.failures[i], if (config.history) minutes[i].congestionMillis else -1))
        }
        return values.joinToString(",") + "," + lifecycle.values().split(',').takeLast(5).joinToString(",")
    }

    private fun resourceData(now: Long): String {
        val channels = balanceView.optJSONArray("Channels")
        val counts = listOf("TCP","UDP","Leases").map { key ->
            if (channels == null) -1L else (0..1).sumOf { channels.getJSONObject(it).getJSONObject("Monitor").getJSONObject("Usage").getLong(key) }
        }
        val totals = listOf("Retiring","Closed","Cancelled","Stalls").map { balanceView.optLong(it,-1L) }
        val pendingCount = lifecycle.values().split(',')[6].toLong()
        return (listOf((now-metrics.start)/1000) + counts + pendingCount + totals + coverage + rule.mode.ordinal).joinToString(",") +
            ";" + heaps.joinToString("|")
    }

    private var balanceView = org.json.JSONObject()
    private val lastEvents = mutableMapOf<String, Long>()
    private var previousWeight = -1
    private var measured = false
    private var collecting = false
    private val rulesReader = WifiRules.Reader()
    private val observer = object : android.os.FileObserver(
        SagerNet.application.noBackupFilesDir.path, android.os.FileObserver.MOVED_TO or android.os.FileObserver.DELETE
    ) {
        override fun onEvent(event: Int, path: String?) {
            if (path == WifiRules.file.name) wake()
        }
    }
    private val changes = Channel<Unit>(Channel.CONFLATED)
    private var resolving = true
    private var hasOnlyRules = false
    private var wifiCaps = false
    private var lastProfileCheck = -1000L
    private var loadedId = -1L
    private var loadedLabel = ""
    private var loadedRoute = "blocked"

    private fun wake() { changes.trySend(Unit) }

    private fun balanceEvent(code: String, details: String = "") {
        val now = SystemClock.elapsedRealtime()
        if (now - (lastEvents[code] ?: -15000L) < 15000) return
        lastEvents[code] = now
        event("balance $code$details")
    }

    private fun configureBalance(value: BalanceSettings) {
        if (value == applied) return
        if (applied != null && value.strategy != applied?.strategy) balanceEvent("strategy")
        if (applied != null && value.strategy == Strategy.ADAPTIVE && value.preset != applied?.preset) balanceEvent("preset")
        if (value.strategy == Strategy.WEIGHTED) balanceEvent("manual")
        val limit = value.limiter
        if (limit != applied?.limiter) {
            if (limit.mode != (applied?.limiter?.mode ?: 0)) balanceEvent(if (limit.mode==0) "rloff" else "rlon")
            if (limit.mode==1) balanceEvent("rlmanual")
            signal.configureLimiter(limit.wire())
        }
        signal.configureSmart(value.flags, value.preference)
        if (!value.history) minutes.forEach { it.clear() }
        signal.configureBalance(value.strategy.ordinal, value.preset.ordinal, value.wifi, value.interval, value.minimum)
        balanceView = org.json.JSONObject()
        applied = value
        previousWeight = -1
        measured = false
        collecting = false
    }

    // Only aggregate numeric data and fixed reason codes cross the bridge.
    private fun updateBalance() {
        val tick = SystemClock.elapsedRealtime()
        val idle = tick-lastReader > 5000 && tick-lastTraffic > 60000 && balanceView.optBoolean("Saving")
        if (tick - lastBalance < (if (idle) 3500 else 850) && balanceView.length() > 0) return
        lastBalance = tick
        val next = org.json.JSONObject(signal.balanceSnapshot())
        val channels = next.optJSONArray("Channels") ?: return
        if (next.optInt("Strategy") != applied?.strategy?.ordinal || next.optInt("Preset") != applied?.preset?.ordinal) return
        val now = SystemClock.elapsedRealtime()
        for (i in 0..1) {
            val c = channels.getJSONObject(i)
            val gen = c.getLong("Generation")
            if (gen != generation(i)) return
            history.sample(i, gen, c.getInt("Count"), now - c.getLong("AgeMillis"), c.getDouble("Last"))
        }
        val wifi = channels.getJSONObject(0)
        val mobile = channels.getJSONObject(1)
        // Never display a positive weight for a link just revoked by Android.
        if (!slots[0].ready || !slots[1].ready) {
            wifi.put("Weight", if (slots[0].ready) 100 else 0)
            mobile.put("Weight", if (slots[1].ready) 100 else 0)
            next.put("Reason", "availability")
        }
        val valid = wifi.getInt("Score") >= 0
        if (valid && !measured) {
            balanceEvent("samples")
            if (applied?.strategy == Strategy.ADAPTIVE) balanceEvent("adaptive")
        }
        val fallback = next.optString("Reason") == "collect"
        if (fallback && !collecting) balanceEvent("fallback")
        collecting = fallback
        measured = valid
        val weight = wifi.getInt("Weight")
        if (previousWeight in 1..99 && kotlin.math.abs(weight - previousWeight) >= 5 &&
            applied?.strategy == Strategy.ADAPTIVE && valid) {
            balanceEvent("weight", " $previousWeight $weight " + next.optString("Reason"))
        }
        previousWeight = weight
        learn(now, next)
        balanceView = next
    }

    private fun updateRecovery() {
        lifecycle.update(SystemClock.elapsedRealtime(), slots[0].ready, slots[1].ready, plan, signal.snapshot())
    }

    override fun probeHosts() = io.nekohasekai.sagernet.database.DataStore.mpProbeHosts

    private fun event(code: String) {
        if (events.size >= 128) events.removeFirst()
        events.addLast("${System.currentTimeMillis()} $code")
    }

    private fun record() {
        previous = slots.mapIndexed { index, slot ->
            if (initGeneration[index] > 0 && slot.generation != initGeneration[index]) {
                balanceEvent("invalid$index")
                initGeneration[index] = 0
                balanceView = org.json.JSONObject()
            }
            metrics.transition(index, SystemClock.elapsedRealtime(), slot.ready, false)
            val key = "${slot.physical} generation=${slot.generation} ${slot.status} ${slot.error} failures=${slot.failures}"
            if (key != previous[index]) event((if (index == 0) "Wi-Fi " else "Cellular ") + key)
            key
        }
        updateRecovery()
    }
    private var closed = false

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val engine = ChannelPolicy()
    private val profile = WifiProfile()
    private var rule = WifiPolicy()
    private var identity = WifiIdentity()
    private var route = "blocked"
    private var plan = Plan(false, false)
    private var pending = true
    private var lossLatch: WifiPolicy? = null
    private var wifiRevision = 0L
    private val requests = arrayOfNulls<ConnectivityManager.NetworkCallback>(2)
    private var passive = false
    private var mainName = ""
    private var wifiName = ""

    override fun preferred() = synchronized(this) { plan.prefer }

    @Synchronized
    override fun wifiRoute(generation: Long): String =
        if (generation > 0 && this.generation(0) == generation) route else "blocked"

    private fun identify(network: Network?): WifiIdentity {
        if (network == null) return WifiIdentity()
        // WifiManager describes the current association, not an arbitrary
        // Network. Reject ambiguity on devices with concurrent Wi-Fi links.
        return runCatching {
            val association = WifiRules.identity()
            if (!association.known) return WifiIdentity()
            val candidates = wifiNetworks()
            if (candidates.singleOrNull() != network) WifiIdentity() else association
        }.getOrDefault(WifiIdentity())
    }

    private fun wifiNetworks() = cm.allNetworks.filter {
        val caps = cm.getNetworkCapabilities(it)
        caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
    }

    private fun revoke() {
        if (route == "direct") event("policy revoked")
        route = "blocked"
        pending = true
        slots[0].rotate()
        signal.notifyChange()
    }

    private fun refreshPolicy() {
        val (network, revision) = synchronized(this) { slots[0].network to wifiRevision }
        val rules = rulesReader.read()
        val observed = identify(network)
        val strict = rules.any { it.enabled && it.mode == ChannelMode.WIFI_ONLY }
        val present = network == null && strict && (wifiNetworks().isNotEmpty() || WifiRules.identity().known)
        val selected = matchWifi(rules, observed)
        val next = synchronized(this) {
            if (closed || revision != wifiRevision) return
            hasOnlyRules = strict
            if (strict && policyPending(network != null, present, wifiCaps, observed, rules)) {
                if (!resolving) {
                    resolving = true
                    revoke()
                    slots[1].rotate()
                    publishNetworks()
                }
                return
            }
            val wasResolving = resolving
            resolving = false
            lifecycle.resolved(SystemClock.elapsedRealtime())
            if (network != null) {
                lossLatch = selected.takeIf { it.mode == ChannelMode.WIFI_ONLY }
            } else {
                lossLatch = rules.firstOrNull { it.enabled && it.id == lossLatch?.id && it.mode == ChannelMode.WIFI_ONLY }
            }
            val target = (lossLatch ?: selected).forAssociation(network != null)
            configureBalance(target.effectiveBalance(rules.firstOrNull { it.default }?.global ?: BalanceSettings()))
            if (identity != observed || rule != target) {
                if (rule.route != target.route || rule.profile != target.profile ||
                    rule.id != target.id || (identity != observed && !target.default)) revoke()
                if (identity != observed && !pending) {
                    signal.invalidateWifiMetrics()
                    balanceView = org.json.JSONObject()
                    balanceEvent("invalid0")
                }
                identity = observed
                rule = target
                reconcile()
                event(if (rule.default) "policy default" else "policy matched")
                event("policy changed")
            }
            if (wasResolving) {
                reconcile()
                publishNetworks()
            }
            target
        }
        val custom = next.route == WifiRoute.CUSTOM_PROFILE
        val now = SystemClock.elapsedRealtime()
        if (custom && network != null && (next.profile != loadedId || now - lastProfileCheck >= 1000)) {
            val entity = AppData.profiles.getById(next.profile)
            loadedRoute = runCatching { profile.load(entity) }.getOrDefault("blocked")
            loadedLabel = entity?.mpName().orEmpty()
            lastProfileCheck = now
            loadedId = next.profile
        } else if (!custom || network == null) {
            loadedId = -1L
            loadedRoute = "blocked"
            loadedLabel = ""
        }
        val encoded = when (next.route) {
            WifiRoute.SAME_AS_MOBILE -> ""
            WifiRoute.DIRECT -> if (observed.known && observed.hasMac && next.trusted && !next.default) "direct" else "blocked"
            WifiRoute.CUSTOM_PROFILE -> loadedRoute
        }
        val label = if (custom) loadedLabel else mainName
        synchronized(this) {
            if (closed || revision != wifiRevision || rule != next) return
            wifiName = label
            if (route != encoded || pending) {
                if (!pending) revoke()
                route = encoded
                pending = false
                if (encoded == "direct") event("policy authorized")
                if (encoded == "blocked") event("policy unavailable")
                publishNetworks()
            }
            reconcile()
        }
    }

    private fun reconcile() {
        val next = engine.decide(rule, slots[0].ready, slots[1].ready, SystemClock.elapsedRealtime())
        val old = plan
        plan = next
        if (next != old) {
            if (old.wifi != next.wifi) slots[0].rotate()
            if (old.mobile != next.mobile) slots[1].rotate()
            if (!next.wifi || !next.mobile) { event("policy released"); balanceEvent("excluded") }
            if (rule.primary >= 0) {
                if (next.prefer != rule.primary) event("policy failover")
                else if (old.prefer >= 0 && old.prefer != next.prefer) event("policy restored")
                if (rule.hot) event("policy standby")
            }
            request(0, !next.wifi)
            if (next.mobile) request(1, false) else release(1)
            publishNetworks()
        }
    }

    @Synchronized
    fun start() {
        mainName = vpn.data.proxy?.profile?.mpName().orEmpty()
        request(0, false)
        event("phase starting")
        observer.startWatching()
        scope.launch {
            while (isActive) {
                try {
                    sampleResources()
                    refreshPolicy()
                    synchronized(this@MultiPathNetworkManager) { if (!closed) { updateRecovery(); runCatching { updateBalance() } } }
                } catch (e: Exception) {
                    synchronized(this@MultiPathNetworkManager) {
                        if (!closed && !resolving) {
                            resolving = true
                            revoke()
                            slots[1].rotate()
                            publishNetworks()
                        }
                    }
                }
                withTimeoutOrNull(1000) { changes.receive() }
            }
        }.invokeOnCompletion { rulesReader.close() }
    }

    private fun release(i: Int) {
        val old = requests[i] ?: return
        requests[i] = null
        runCatching { cm.unregisterNetworkCallback(old) }
        if (i == 1) slots[i].clear()
    }

    private fun request(i: Int, observeOnly: Boolean) {
        if (requests[i] != null && (i == 1 || passive == observeOnly)) return
        release(i)
        if (i == 0) passive = observeOnly
        val slot = slots[i]
        val request = NetworkRequest.Builder()
            .addTransportType(slot.transport)
            // A Wi-Fi association without Internet must not look like a disconnect.
            .apply { if (i == 1) addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) }
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val caps = if (Build.VERSION.SDK_INT < 26) cm.getNetworkCapabilities(network) else null
                synchronized(this@MultiPathNetworkManager) {
                    if (requests[i] === this) update(slot, network, caps, true)
                }
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                synchronized(this@MultiPathNetworkManager) {
                    if (requests[i] === this) update(slot, network, caps, false)
                }
            }

            override fun onLost(network: Network) {
                synchronized(this@MultiPathNetworkManager) {
                    if (requests[i] === this) update(slot, network, null, false, lost = true)
                }
            }

            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                synchronized(this@MultiPathNetworkManager) {
                    if (!closed && requests[i] === this && slot.blocked(network, blocked)) { publishNetworks(); wake() }
                }
            }
        }
        requests[i] = cb
        runCatching {
            if (observeOnly) cm.registerNetworkCallback(request, cb) else cm.requestNetwork(request, cb)
        }.onFailure {
            requests[i] = null
            slot.clear()
            slot.status = "denied"
            record()
        }
    }

    @Synchronized
    private fun update(slot: MultiPathLink<Network>, network: Network, caps: NetworkCapabilities?, available: Boolean, lost: Boolean = false) {
        if (closed) return
        if (!available && slot.network != network) return
        if (slot === slots[0] && (lost || available && slot.network != network)) {
            wifiRevision++
            if (available && hasOnlyRules && !resolving) {
                resolving = true
                slots[1].rotate()
            }
            revoke()
        }
        if (slot === slots[0]) wifiCaps = !lost && caps != null
        val suspended = caps != null && Build.VERSION.SDK_INT >= 28 &&
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
        slot.physical = when {
            lost -> "missing"
            caps == null -> "connected"
            suspended -> "suspended"
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) -> "validated"
            else -> "unvalidated"
        }
        val valid = caps != null && caps.hasTransport(slot.transport) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            !suspended
        val changed = when {
            lost -> slot.lost(network)
            available -> slot.available(network, valid)
            else -> slot.capabilities(network, valid)
        }
        if (changed) publishNetworks() else record()
        wake()
    }

    private fun publishNetworks() {
        signal.notifyChange()
        record()
        if (vpn.conn != null) runCatching { vpn.updateUnderlyingNetwork() }
    }

    @Synchronized
    fun networks() = slots.indices.filter { generation(it) > 0 }.mapNotNull { slots[it].network }.toTypedArray()

    @Synchronized
    override fun generation(channel: Int): Long {
        if (closed || resolving || (channel == 0 && (!plan.wifi || pending || route == "blocked")) ||
            (channel == 1 && !plan.mobile)) return 0
        return slots[channel].generation
    }

    @Synchronized
    private fun current(channel: Int, generation: Long): Network {
        val slot = slots[channel]
        check(!closed && generation > 0 && this.generation(channel) == generation)
        val network = checkNotNull(slot.network)
        if (channel == 0 && route == "direct" && (identify(network) != identity || !identity.known || !identity.hasMac)) {
            wifiRevision++
            revoke()
            wake()
            error("Wi-Fi identity changed")
        }
        return network
    }

    override fun bindTransport(fd: Int, channel: Int, generation: Long) {
        val network = current(channel, generation)
        check(vpn.protect(fd)) { "VPN socket protection failed" }
        ParcelFileDescriptor.fromFd(fd).use { network.bindSocket(it.fileDescriptor) }
        current(channel, generation)
    }

    override fun resolveEndpoint(host: String, channel: Int, generation: Long): String {
        val addresses = current(channel, generation).getAllByName(host)
        current(channel, generation)
        return addresses.mapNotNull { it.hostAddress }.joinToString(" ")
    }

    @Synchronized
    override fun report(channel: Int, generation: Long, state: String, active: Long, up: Long, down: Long) {
        val slot = slots[channel]
        if (!closed && this.generation(channel) == generation && generation > 0) {
            if (state.startsWith("retry:") && slot.status != "retry") metrics.failures[channel]++
            val ready = slot.ready
            if (state == "checking" && initGeneration[channel] != generation) {
                initGeneration[channel] = generation
                event("phase init$channel")
            }
            if (up-slot.up + down-slot.down >= 4096) lastTraffic = SystemClock.elapsedRealtime()
            slot.report(state, active, up, down, System.currentTimeMillis())
            if (ready != slot.ready) {
                lastBalance = -1000L
                if (!slot.ready || slot.reconnects > 0) balanceEvent(if (slot.ready) "recovered$channel" else "degraded$channel")
                wake()
            }
            if (state != "stats") {
                if (state == "unsupported" && channel == 0) event("policy unavailable")
                record()
            }
            // The existing Go observers report once a second per channel.
            // Use one clock source, even if the two reports are out of phase.
            if (state == "stats" && channel == slots.indices.firstOrNull { this.generation(it) > 0 }) {
                val channels = balanceView.optJSONArray("Channels")
                val weights = when {
                    applied?.history != true || applied?.strategy != Strategy.ADAPTIVE -> emptyList()
                    slots.count { it.ready } == 1 -> slots.map { if (it.ready) 100.0 else 0.0 }
                    slots.all { it.ready } && channels != null && (0..1).all { channels.getJSONObject(it).optInt("Weight") in 1..99 } ->
                        List(2) { channels.getJSONObject(it).getDouble("Weight") }
                    else -> emptyList()
                }
                metrics.sample(SystemClock.elapsedRealtime(), counters(), weights)
            }
        }
    }

    @Synchronized
    fun snapshot() = slots.joinToString(";") { it.snapshot() } + ";" + events.joinToString("\n")

    private fun counters() = slots.flatMap { listOf(it.up, it.down) }

    // One atomic snapshot. Send only new samples after the initial backfill.
    fun dashboard(epoch: Long, after: Long, action: Int): String {
        if (action in 10..15) {
            val now = SystemClock.elapsedRealtime()
            val snapshots = synchronized(this) { minutes.map { it.window(now, historyWindows[action-10]) } }
            return "$now;" + snapshots.joinToString(";") { it() }
        }
        return currentDashboard(epoch, after, action)
    }

    @Synchronized
    private fun currentDashboard(epoch: Long, after: Long, action: Int): String {
        val now = SystemClock.elapsedRealtime()

        if (action == 20) return resourceData(now)
        if (action == 21) return summary()
        if (epoch == metrics.epoch) {
            if (action == 1) {
                metrics.reset(now, counters())
                minutes.forEach { it.clear() }
                history.clear()
                heaps.clear()
                lastResource = -60000L
            }
            if (action == 2) events.clear()
        }
        val header = listOf(metrics.start, metrics.epoch, now, metrics.peaks[0], metrics.peaks[1],
            initialHosts.hashCode(), startup, recovery,
            lifecycle.state(slots.count { it.ready }, plan,
                (resolving && hasOnlyRules && wifiCaps) || (!plan.mobile && rule.blockLoss && slots[0].network == null), recovery)).joinToString(",")
        val channels = slots.mapIndexed { i, slot ->
            val fields = slot.snapshot().split(',').toMutableList()
            fields[2] = metrics.bytes(2*i, slot.up).toString()
            fields[3] = metrics.bytes(2*i+1, slot.down).toString()
            fields.joinToString(",") + ",${slot.ready},${slot.generation},${metrics.uptime(i, now)},${metrics.failures[i]}"
        }
        if (after < 0) return listOf(header, channels[0], channels[1], "", "").joinToString(";")
        lastReader = now
        val policy = org.json.JSONObject().put("timing", lifecycle.values()).put("name",rule.name).put("default",rule.default)
            .put("route",rule.route.name).put("mode",rule.mode.name).put("prefer",plan.prefer)
            .put("wifi",plan.wifi).put("mobile",plan.mobile).put("main",mainName).put("custom",wifiName)
            .put("missing",route == "blocked" && !pending).put("permission",!identity.known)
            .put("hot",rule.hot).put("pending",pending)
            .put("history", applied?.history == true).put("learning", ((applied?.flags ?: 0) and 1) != 0).put("balance", balanceView).put("probes", history.encode()).toString()
        val points = metrics.history.asReversed().asSequence().takeWhile { epoch != metrics.epoch || it.time > after }
            .toList().asReversed()
            .joinToString("|") { it.encode() }
        return listOf(header, channels[0], channels[1], points, events.joinToString("\n"), android.util.Base64.encodeToString(policy.toByteArray(), android.util.Base64.NO_WRAP)).joinToString(";")
    }

    override fun close() {
        val registered = synchronized(this) {
            closed = true
            signal.shutdown()
            observer.stopWatching()
            slots.forEach { it.clear() }
            scope.cancel()
            requests.filterNotNull().also { requests.fill(null) }
        }
        registered.forEach { runCatching { cm.unregisterNetworkCallback(it) } }
    }
}
