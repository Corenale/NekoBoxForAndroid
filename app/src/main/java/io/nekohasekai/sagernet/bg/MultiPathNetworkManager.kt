package io.nekohasekai.sagernet.bg

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.ParcelFileDescriptor
import io.nekohasekai.sagernet.SagerNet
import libcore.MultiPathPlatform

/** One request per transport. Generation zero never authorizes a socket. */
internal class MultiPathNetworkManager(private val vpn: VpnService) : MultiPathPlatform, AutoCloseable {
    private class Slot(val transport: Int) {
        var network: Network? = null
        var generation = 0L
        var valid = false
        var blocked = false
        var status = "missing,0,0,0"
    }

    private val slots = listOf(
        Slot(NetworkCapabilities.TRANSPORT_WIFI),
        Slot(NetworkCapabilities.TRANSPORT_CELLULAR),
    )
    private val cm = SagerNet.connectivity
    private val callbacks = mutableListOf<ConnectivityManager.NetworkCallback>()
    private var sequence = 0L
    private var closed = false

    @Synchronized
    fun start() {
        for (slot in slots) {
            val request = NetworkRequest.Builder()
                .addTransportType(slot.transport)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    // Android 6/7 do not guarantee an initial capabilities callback.
                    update(slot, network, if (Build.VERSION.SDK_INT < 26) cm.getNetworkCapabilities(network) else null, true)
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) =
                    update(slot, network, caps, false)

                override fun onLost(network: Network) = update(slot, network, null, false, lost = true)

                override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                    synchronized(this@MultiPathNetworkManager) {
                        if (slot.network != network || closed) return
                        slot.blocked = blocked
                        refresh(slot)
                    }
                }
            }
            runCatching { cm.requestNetwork(request, cb) }
                .onSuccess { callbacks.add(cb) }
                .onFailure { slot.status = "denied,0,0,0" }
        }
    }

    @Synchronized
    private fun update(slot: Slot, network: Network, caps: NetworkCapabilities?, available: Boolean, lost: Boolean = false) {
        if (closed || (!available && slot.network != network)) return
        if (slot.network?.networkHandle != network.networkHandle || lost) {
            slot.generation = 0
            slot.blocked = false
        }
        slot.network = if (lost) null else network
        slot.valid = caps != null && caps.hasTransport(slot.transport) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            (Build.VERSION.SDK_INT < 28 || caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED))
        refresh(slot)
    }

    private fun refresh(slot: Slot) {
        if (!slot.valid || slot.blocked) {
            slot.generation = 0
            slot.status = when {
                slot.network == null -> "missing,0,0,0"
                slot.blocked -> "denied,0,0,0"
                else -> "invalid,0,0,0"
            }
        } else if (slot.generation == 0L) {
            slot.generation = ++sequence
            slot.status = "checking,0,0,0"
        } else return
        if (vpn.conn != null) vpn.updateUnderlyingNetwork()
    }

    @Synchronized
    fun networks() = slots.filter { it.generation > 0 }.mapNotNull { it.network }.toTypedArray()

    @Synchronized
    override fun generation(channel: Int) = slots[channel].generation

    @Synchronized
    private fun current(channel: Int, generation: Long): Network {
        val slot = slots[channel]
        check(!closed && generation > 0 && slot.generation == generation)
        return checkNotNull(slot.network)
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
        if (!closed && slot.generation == generation) slot.status = "$state,$active,$up,$down"
    }

    @Synchronized
    fun snapshot() = slots.joinToString(";") { it.status }

    override fun close() {
        val registered = synchronized(this) {
            closed = true
            slots.forEach { it.generation = 0; it.network = null }
            callbacks.toList().also { callbacks.clear() }
        }
        registered.forEach { runCatching { cm.unregisterNetworkCallback(it) } }
    }
}
