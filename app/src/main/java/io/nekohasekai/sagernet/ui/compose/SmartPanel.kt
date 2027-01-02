package io.nekohasekai.sagernet.ui.compose

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.bg.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import org.json.JSONObject
import android.content.Intent
import android.provider.Settings
import android.content.pm.PackageManager
import android.Manifest
import android.location.LocationManager
import android.net.Uri
import android.os.Build

@Composable
internal fun IdentityHelp() {
    val context = LocalContext.current
    val labels = stringArrayResource(R.array.sm_identity)
    fun granted(p: String) = androidx.core.content.ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED
    val reason = when {
        !granted(Manifest.permission.ACCESS_COARSE_LOCATION) && !granted(Manifest.permission.ACCESS_FINE_LOCATION) -> 0
        !granted(Manifest.permission.ACCESS_FINE_LOCATION) -> 1
        Build.VERSION.SDK_INT >= 28 && context.getSystemService(LocationManager::class.java)?.isLocationEnabled == false -> 2
        Build.VERSION.SDK_INT >= 29 && !granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION) -> 3
        else -> 4
    }
    Text(labels[reason] + ". " + labels[6])
    if (reason < 4) TextButton({
        val intent = if (reason == 2) Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
            else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + context.packageName))
        runCatching { context.startActivity(intent) }
    }) { Text(labels[5]) }
}

@Composable
internal fun WhyWeights(b: JSONObject, wifi: Int) {
    val decision = b.optJSONObject("Decision") ?: return
    if (!decision.has("Floor") || !decision.has("Target")) return
    var show by rememberSaveable { mutableStateOf(false) }
    TextButton({ show = !show }) { Text(stringResource(R.string.sm_why)) }
    if (!show) return
    if (wifi == 0 || wifi == 100 || decision.optInt("Limit") == 0) {
        Text(stringResource(reasonLabel(b.optString("Reason"))))
        return
    }
    val l = stringArrayResource(R.array.sm_decision)
    Text(l[0] + " " + decision.getInt("Target") + "% · " + l[1] + " $wifi%")
    Text(l[2] + " " + decision.getInt("Floor") + "% · " + l[3] + " " + decision.getInt("Limit"))
    listOf("Recovery","FloorApplied","Limited").forEachIndexed { i, key -> if (decision.optBoolean(key)) Text(l[i+4]) }
    val factors = decision.optJSONArray("Metrics") ?: return
    if (b.getJSONArray("Channels").getJSONObject(0).optInt("Score",-1) < 0) return
    Text(l[7])
    val detail = stringArrayResource(R.array.rl_limits)
    Text(detail[23])
    val mobile = stringResource(R.string.mp_mobile)
    if (b.optJSONObject("Limiter")?.optJSONArray("Channels")?.let { links ->
        (0..1).any { side -> (0..1).any { links.optJSONArray(side)?.optJSONObject(it)?.optBoolean("Bound")==true } }
    }==true) Text(detail[15])
    for (i in 0..4) {
        val x = factors.optDouble(i)
        if (!x.isFinite()) continue
        val raw = decision.optJSONArray("Raw")?.optJSONArray(i)
        val a = raw?.optDouble(0) ?: -1.0
        val c = raw?.optDouble(1) ?: -1.0
        val change = decision.optJSONArray("Contribution")?.optDouble(i)
        Text(l[i+8],style=MaterialTheme.typography.titleMedium)
        if (a>=0 && c>=0) Text("Wi-Fi "+probeText(a)+" · "+mobile+" "+probeText(c))
        else if (i!=0 || decision.optDouble("Ratio",0.0)<=0) Text(detail[20])
        if (abs(x-.5)>.005) Text(detail[17]+" · "+if (x>.5) "Wi-Fi" else mobile)
        Text(detail[19]+" · "+probeText(x*100)+"/100")
        if (change!=null && change.isFinite()) Text(detail[18]+" · "+"%+.2f".format(change))
    }
    val score = b.getJSONArray("Channels").getJSONObject(0).getInt("Score")
    val appliedDelta = decision.getInt("Target") - score
    if (appliedDelta != 0) Text(stringResource(R.string.sm_correction) + " " + "%+d".format(appliedDelta))
    if (decision.optDouble("Ratio") > 0) Text(l[13] + " · " + probeText(decision.getDouble("Ratio")*100) + "%")
}

@Composable
internal fun SmartDetails(policy: JSONObject, q: JSONObject, index: Int, expanded: Boolean, ready: Boolean) {
    val m = q.optJSONObject("Monitor") ?: return
    val b = policy.getJSONObject("balance")
    val adaptive = b.optInt("Strategy") == 1 && policy.optBoolean("learning")
    if (adaptive && ready) Text(stringArrayResource(R.array.sm_states)[m.optInt("State").coerceIn(0,6)])
    if (!expanded || !ready) return
    val l = stringArrayResource(R.array.sm_detail)
    val u = m.optJSONObject("Usage") ?: JSONObject()
    listOf("Open","Opening","Active","Idle","LongIdle","Closing","Stalled","Effective","RecentBytes").forEachIndexed { i,k ->
        Text(l[i+5] + " · " + if (k == "Effective") probeText(u.optDouble(k)) else u.optString(k,"—"))
    }
    val extra = stringArrayResource(R.array.rl_limits)
    Text(extra[21]+" · "+u.optString("Light","—"))
    if (!adaptive && b.optJSONObject("Limiter")?.optInt("Mode")!=2) return
    val d = stringArrayResource(R.array.sm_directions)
    d.getOrNull(m.optInt("Direction",-1))?.let { Text(it) }
    val samples = m.optJSONArray("Counts") ?: org.json.JSONArray()
    val count = samples.optInt(0)
    val phase = when {
        m.optBoolean("BaselineExpired") -> 3
        count==0 -> 0
        count<3 -> 1
        m.optInt("State")==0 -> 4
        else -> 2
    }
    Text(stringArrayResource(R.array.rl_baseline)[phase]+" · "+extra[22]+" "+minOf(count,3)+"/3")
    val latency = m.optJSONArray("Latencies") ?: org.json.JSONArray()
    for (i in 0..3) {
        val label = if (i == 0) l[14] else l[16] + " · " + d[i]
        Text(label + " · " + if (samples.optInt(i) < (if (i == 0) 3 else 2)) "—" else probeText(latency.optDouble(i)))
    }
    val category = m.optInt("Category").coerceIn(0,4)
    Text(stringResource(R.string.sm_loaded) + " · " + stringArrayResource(R.array.sm_categories)[category])
    if (category > 0 && m.has("Increase") && m.has("Relative")) Text("%.1f %s (%.1f%%)".format(m.getDouble("Increase"), stringResource(R.string.mb_ms), m.getDouble("Relative")))
    for (i in 0..1) {
        val r = m.optJSONArray("Rates")?.optJSONObject(i) ?: continue
        val valid = r.optInt("Count") >= 5 && r.has("Confidence") && r.has("Age")
        Text(d[i+1] + " · " + l[0] + " · " + if (!valid) "—" else probeText(r.optDouble("Typical")) + " / " + probeText(r.optDouble("Recent")))
        if (valid) Text(l[1]+" "+probeText(100*r.getDouble("Confidence"))+"% · "+l[2]+" "+r.getInt("Count")+" · "+l[3]+" "+r.getInt("Age"))
    }
    val decisionRates = b.optJSONObject("Decision") ?: return
    if (q.optInt("Score",-1) >= 0 && decisionRates.optDouble("Ratio",0.0)>0) {
        listOf("Download","Upload").forEachIndexed { i, key ->
            val part = decisionRates.optDouble(key,-1.0)
            if (part >= 0) Text(d[i+1]+" · "+l[15]+" "+probeText(if (index==0) part else 100-part)+"/100")
        }
    }
    if (m.optInt("LastDegradation",-1) >= 0) Text(l[4]+" · "+m.getInt("LastDegradation"))
    val decision = decisionRates
    if (decision.optInt("Limit") > 0 && decision.has("Target") && q.optInt("Weight") in 1..99) {
        val target = decision.getInt("Target").let { if (index == 0) it else 100-it }
        Text(l[17]+" · $target%")
        if (decision.optBoolean("Recovery")) Text(l[18]+" · "+abs(target-q.getInt("Weight")))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SmartChart(kind: Int, data: List<Map<Long,Double>>, end: Long, span: Int, seconds: Boolean = false, events: List<Map<Long,Double>> = emptyList(), latencyMode: Int = 0) {
    val colors = palette()
    val labels = if (kind == 6) stringArrayResource(R.array.sm_process).take(2)
        else listOf(stringResource(R.string.mp_wifi), stringResource(R.string.mp_mobile))
    val percent = kind in 3..5
    val ceiling = if (percent) 100.0 else data.maxOf { it.values.maxOrNull() ?: 0.0 }.coerceAtLeast(.01)
    var selected by rememberSaveable(span) { mutableLongStateOf(-1) }
    var mask by rememberSaveable { mutableIntStateOf(3) }
    val start = end-span+1
    Panel(stringArrayResource(R.array.sm_charts)[kind]) {
        if (kind == 2) Text(stringArrayResource(R.array.rl_history)[latencyMode])
        FlowRow {
            labels.forEachIndexed { i, name ->
                val bit = 1 shl i
                FilterChip(mask and bit != 0, { if (mask != bit) mask = mask xor bit }, { Text("● $name", color = colors[i]) })
            }
        }
        if (data.all { it.isEmpty() }) { Text("—"); return@Panel }
        Text(if (percent) "100%" else probeText(ceiling))
        if (events.isNotEmpty()) {
            Text(stringArrayResource(R.array.rl_history)[4])
            data.forEachIndexed { i, line ->
                if (line.isNotEmpty() && mask and (1 shl i) != 0) {
                    Text(labels[i]+" · "+listOf(line.values.min(),line.values.average(),line.values.max()).joinToString(" / ") { probeText(it) })
                }
            }
        }
        val current by rememberUpdatedState(start)
        Canvas(Modifier.fillMaxWidth().height(132.dp).pointerInput(span) {
            detectTapGestures { selected = current + (it.x/size.width*(span-1)).toInt() }
        }) {
            val step = size.width / (span-1)
            if (selected in start..end) {
                val x = step*(selected-start).toFloat()
                drawLine(colors[2],Offset(x,0f),Offset(x,size.height),1.dp.toPx())
            }
            for (i in 0..1) {
                if (mask and (1 shl i) == 0) continue
                var last: Offset? = null
                for (time in start..end) {
                    val flags = events.getOrNull(i)?.get(time)?.toInt() ?: 0
                    for (bit in 0..3) if (flags and (1 shl bit) != 0) {
                        val x = step*(time-start).toFloat()
                        val y = (bit*2+i+1)*size.height/10
                        drawLine(colors[i],Offset(x,y),Offset(x,y+5.dp.toPx()),3.dp.toPx())
                    }
                    val v = data[i][time]
                    if (v == null) { last = null; continue }
                    val point = Offset(step*(time-start).toFloat(), size.height*(1f-(v/ceiling).toFloat()))
                    val previous = last
                    if (previous != null) drawLine(colors[i], previous, point, 2.dp.toPx())
                    else drawCircle(colors[i], 2.dp.toPx(), point)
                    if (time == selected) drawCircle(colors[i], 5.dp.toPx(), point)
                    last = point
                }
            }
        }
        val unit = if (seconds) 1000L else 60000L
        val anchor = System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime()
        fun clock(t: Long) = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(anchor+t*unit))
        Text("0   ·   " + clock(start) + " – " + clock(end))
        if (selected in start..end) {
            Text(clock(selected))
            for ((i, line) in events.withIndex()) {
                val flags = line[selected]?.toInt() ?: continue
                for (bit in 0..3) if (flags and (1 shl bit) != 0) Text(labels[i]+" · "+stringArrayResource(R.array.rl_history)[5+bit])
            }
            for (i in 0..1) if (mask and (1 shl i) != 0) Text(labels[i] + " · " + (data[i][selected]?.let { probeText(it) + if (percent) "%" else "" } ?: "—"))
        }
    }
}

private fun minuteValues(line: String): List<Map<Long,Double>> {
    val series = List(9) { mutableMapOf<Long,Double>() }
    line.split('|').filter(String::isNotBlank).forEach { row ->
        val a = row.split(',').map(String::toLong)
        fun add(i: Int, n: Long, divisor: Long, scale: Double) {
            if (divisor > 0) series[i][a[0]] = n.toDouble()*scale/divisor
        }
        add(0,a[1],a[3],.008)
        add(1,a[2],a[3],.008)
        add(2,a[12],a[11],1.0)
        add(3,a[7],a[8],1.0)
        add(4,a[4],a[3],100.0)
        add(5,a[5],a[6],100.0)
        if (a[11]>0) { add(6,a[13],1,1.0); add(7,a[14],1,1.0) }
        if (a.getOrNull(17)?.let { it > 0 } == true) add(8,a[17],1,1.0)
    }
    return series
}

@Composable
internal fun HistoryPage(service: ServiceProvider, resources: Boolean) {
    var period by rememberSaveable { mutableIntStateOf(0) }
    val owner = LocalLifecycleOwner.current
    var rows by remember(period) { mutableStateOf(emptyList<String>()) }
    var series by remember(period) { mutableStateOf(emptyList<List<Map<Long,Double>>>()) }
    val provider by rememberUpdatedState(service)
    LaunchedEffect(owner, resources, period) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            do {
                val binder = provider()
                val raw = withContext(Dispatchers.IO) {
                    runCatching { binder?.multiPathDashboard(0,0,if (resources) 20 else 10+period)?.split(';').orEmpty() }.getOrDefault(emptyList())
                }
                series = withContext(Dispatchers.Default) {
                    if (resources || raw.size != 3) emptyList() else raw.drop(1).map(::minuteValues)
                }
                rows = raw
                delay(60000)
            } while (true)
        }
    }
    var fit by rememberSaveable { mutableStateOf(true) }
    var latencyMode by rememberSaveable { mutableIntStateOf(0) }
    val end = rows.firstOrNull()?.toLongOrNull()?.div(60000) ?: 0L
    val first = series.mapNotNull { it[0].keys.minOrNull() }.minOrNull()
    val span = fittedSpan(historyWindows[period],end,first,fit)

    LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Text(stringResource(R.string.sm_note))
            if (!resources) {
                val l = stringArrayResource(R.array.rl_history)
                Choices(stringArrayResource(R.array.sm_hours).toList(),period) { period = it }
                FilterChip(fit,{ fit = !fit },{ Text(l[3]) })
                Text(l[9])
                Choices(l.take(3),latencyMode) { latencyMode = it }
            }
        }
        if (resources && rows.size == 2) item {
            val heap = rows[1].split('|').filter(String::isNotBlank).map { it.split(',').map(String::toLong) }
            val labels = stringArrayResource(R.array.sm_process)
            val last = heap.lastOrNull()
            Panel(stringResource(R.string.sm_resources)) {
                if (last != null) for (i in 1..4) {
                    Text(labels[i-1]+" · "+when {
                        last[i] < 0 -> "—"
                        i < 3 -> probeText(last[i]/1048576.0)
                        else -> last[i].toString()
                    })
                }
                val stats = rows[0].split(',').map(String::toLong)
                stats.dropLast(1).forEachIndexed { i, n ->
                    Text(labels[4+i]+" · "+when {
                        n < 0 -> "—"
                        i in 9..12 -> stringResource(if (n == 1L) android.R.string.yes else android.R.string.no)
                        else -> n.toString()
                    })
                }
                Text(labels.last()+" · "+stringResource(modeLabel(ChannelMode.entries[stats.last().toInt()])))
            }
            if (last != null) SmartChart(6,List(2) { i -> heap.associate { it[0]/60000 to it[1+i]/1048576.0 } },last[0]/60000,1440)
        }
        if (series.size == 2 && rows.size == 3) items(6) { i ->
            val key = if (i==2) listOf(2,6,7)[latencyMode] else i
            SmartChart(i, series.map { it[key] },end,span,events=series.map { it[8] },latencyMode=latencyMode)
        }
    }
}

// Display only. Never feed a cached Android callback into Direct authorization.
@Composable
internal fun visibleWifiName(generation: String): String {
    val owner = LocalLifecycleOwner.current
    var name by remember(generation) { mutableStateOf("") }
    LaunchedEffect(owner, generation) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val native = SagerNet.application.nativeInterface
            if (!native.hasForegroundWifiLocationPermission()) return@repeatOnLifecycle
            val cm = SagerNet.connectivity
            name = WifiRules.identity().ssid
            if (Build.VERSION.SDK_INT < 31) {
                try { kotlinx.coroutines.awaitCancellation() } finally { name = "" }
            }
            val request = android.net.NetworkRequest.Builder()
                .addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI)
                .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
            val names = mutableMapOf<android.net.Network,String>()
            val callback = object : android.net.ConnectivityManager.NetworkCallback(
                android.net.ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO
            ) {
                override fun onCapabilitiesChanged(network: android.net.Network, caps: android.net.NetworkCapabilities) {
                    val info = caps.transportInfo as? android.net.wifi.WifiInfo
                    val ssid = info?.ssid.orEmpty().removeSurrounding("\"")
                    names[network] = ssid.takeIf { WifiIdentity(it).known }.orEmpty()
                    name = names.values.singleOrNull().orEmpty()
                }
                override fun onLost(network: android.net.Network) {
                    names.remove(network)
                    name = names.values.singleOrNull().orEmpty()
                }
            }
            try {
                cm.registerNetworkCallback(request,callback,android.os.Handler(android.os.Looper.getMainLooper()))
                kotlinx.coroutines.awaitCancellation()
            } catch (_: SecurityException) {
                name = ""
            } catch (e: RuntimeException) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                name = ""
            } finally {
                runCatching { cm.unregisterNetworkCallback(callback) }
                name = ""
            }
        }
    }
    return name
}
