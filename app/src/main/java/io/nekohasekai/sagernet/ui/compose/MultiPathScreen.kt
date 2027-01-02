package io.nekohasekai.sagernet.ui.compose

import android.content.ClipData
import android.content.ClipboardManager
import android.telephony.TelephonyManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.aidl.ISagerNetService
import io.nekohasekai.sagernet.bg.*
import io.nekohasekai.sagernet.database.DataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

internal typealias ServiceProvider = () -> ISagerNetService?

private data class Channel(val fields: List<String>) {
    val state = fields[0]
    val active = fields[1].toLong()
    val up = fields[2].toLong()
    val down = fields[3].toLong()
    val physical = fields[4]
    val ready = fields[10].toBoolean()
}

private data class Dashboard(
    val start: Long, val epoch: Long, val now: Long, val peaks: List<Double>,
    val phase: String, val pending: Boolean, val links: List<Channel>, val points: List<MpPoint>, val log: List<String>, val policy: org.json.JSONObject,
) {
    fun rate(index: Int) = points.lastOrNull()?.takeIf { now - it.time < 2500 }?.rates?.get(index) ?: 0.0
    fun speed(direction: Int) = rate(direction) + rate(direction + 2)
}

private class Feed {
    var data by mutableStateOf<Dashboard?>(null)
    var connected by mutableStateOf(false)
    var action by mutableIntStateOf(0)

    suspend fun update(service: ISagerNetService?, compact: Boolean, savedHosts: String) {
        val old = data
        val command = action
        action = 0
        val raw = withContext(Dispatchers.IO) {
            runCatching { service?.multiPathDashboard(old?.epoch ?: 0,
                if (compact) -1 else old?.points?.lastOrNull()?.time ?: 0, command) }.getOrNull()
        }
        connected = raw != null
        if (raw.isNullOrEmpty()) {
            data = null
            return
        }
        val parts = raw.split(';')
        val h = parts[0].split(',')
        val epoch = h[1].toLong()
        val now = h[2].toLong()
        val points = old?.takeIf { it.epoch == epoch }?.points.orEmpty()
        val added = parts[3].split('|').filter { it.isNotEmpty() }.map {
            val cells = it.split(',')
            MpPoint(cells.first().toLong(), cells.drop(1).map(String::toDouble))
        }
        data = Dashboard(h[0].toLong(), epoch, now, listOf(h[3].toDouble(), h[4].toDouble()),
            h[8], h.subList(5, 8).joinToString(",") != savedHosts, (1..2).map { Channel(parts[it].split(',')) },
            (points + added).takeLast(900).dropWhile { now - it.time > 900000 },
            parts[4].lines().filter { it.isNotBlank() },
            parts.getOrNull(5)?.let { org.json.JSONObject(String(android.util.Base64.decode(it, android.util.Base64.NO_WRAP))) } ?: org.json.JSONObject())
    }

    fun status(enabled: Boolean): Int {
        val d = data
        return when {
            !connected -> R.string.mp_disconnected
            d == null && !enabled -> R.string.mp_disabled
            d == null -> R.string.mr_stopped
            !enabled || d.pending -> R.string.mp_pending
            d.phase == "unavailable" -> R.string.mp_none
            d.phase == "connected" -> if (d.links.all { it.ready }) R.string.mp_both else R.string.mp_connected
            else -> phaseLabel(d.phase)
        }
    }
}

@Composable
private fun rememberFeed(service: ServiceProvider, compact: Boolean = false, paused: Boolean = false): Feed {
    val feed = remember { Feed() }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner, paused) {
        if (paused) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val savedHosts = withContext(Dispatchers.IO) { listOf(DataStore.mpProbeHosts.hashCode(), DataStore.mpStartup, DataStore.mpRecovery).joinToString(",") }
            while (true) {
                feed.update(service(), compact, savedHosts)
                delay(1000)
            }
        }
    }
    return feed
}

@Composable
internal fun MultiPathRow(enabled: Boolean, service: ServiceProvider, open: () -> Unit, change: (Boolean) -> Unit) {
    val feed = rememberFeed(service, true)
    ListItem(
        headlineContent = { Text(stringResource(R.string.mp_name)) },
        supportingContent = { Text(stringResource(feed.status(enabled))) },
        leadingContent = { Icon(painterResource(R.drawable.ic_baseline_call_split_24), null) },
        trailingContent = { Switch(enabled, change) },
        modifier = Modifier.clickable(onClick = open),
    )
}

private fun duration(ms: Long) = "%02d:%02d:%02d".format(ms/3600000, ms/60000%60, ms/1000%60)
private fun clock(time: Long) = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault()).format(Date(time))

private class Units(val speeds: List<String>, val sizes: List<String>) {
    fun rate(n: Double) = mpMeasure(n, speeds, 1000)
    fun bytes(n: Long) = mpMeasure(n.toDouble(), sizes, 1024)
}

@Composable
internal fun palette(): List<Color> {
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    return listOf(if (dark) Color(0xff65d5ff) else Color(0xff0076ae),
        if (dark) Color(0xff67df99) else Color(0xff14743e), MaterialTheme.colorScheme.onSurface)
}

@Composable
internal fun Panel(title: String, content: @Composable ColumnScope.() -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MultiPathScreen(page: String, navigate: (String) -> Unit, service: ServiceProvider, menu: () -> Unit) {
    val feed = rememberFeed(service, paused = page in listOf("options","history","resources"))
    var enabled by remember { mutableStateOf(DataStore.enableMultiPath) }
    val speeds = stringResource(R.string.mp_rate_units)
    val sizes = stringResource(R.string.mp_units)
    val units = remember(speeds, sizes) { Units(speeds.split(','), sizes.split(',')) }
    val home = page == "home"
    Scaffold(topBar = {
        TopAppBar(title = { Text(stringResource(when (page) {
            "history" -> R.string.sm_history
            "resources" -> R.string.sm_resources
            "events" -> R.string.mp_events
            "rules" -> R.string.wp_rules
            "options" -> R.string.mp_options
            else -> R.string.mp_name
        })) }, navigationIcon = {
            IconButton(onClick = { if (home) menu() else navigate("home") }) {
                Icon(painterResource(if (home) R.drawable.ic_navigation_menu else R.drawable.baseline_arrow_back_24), stringResource(R.string.mp_name))
            }
        }, actions = {
            if (home) Switch(enabled, { enabled = it; DataStore.enableMultiPath = it }, Modifier.padding(end = 12.dp))
        })
    }) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when (page) {
                "rules" -> WifiPoliciesScreen(policyName(feed.data))
                "events" -> Events(feed, navigate)
                "history", "resources" -> HistoryPage(service, page == "resources")
                "options" -> Options { navigate("home") }
                else -> Home(feed, units, enabled, navigate)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Home(feed: Feed, units: Units, enabled: Boolean, navigate: (String) -> Unit) {
    var period by rememberSaveable { mutableIntStateOf(60) }
    var mask by rememberSaveable { mutableIntStateOf(7) }
    LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Text(stringResource(feed.status(enabled)), style = MaterialTheme.typography.titleLarge)
            feed.data?.let { Text(stringResource(R.string.mp_duration, duration(it.now - it.start))) }
            FlowRow {
                TextButton(onClick = { navigate("rules") }) { Text(stringResource(R.string.wp_rules)) }
                TextButton(onClick = { navigate("events") }) { Text(stringResource(R.string.mp_events)) }
                TextButton(onClick = { navigate("options") }) { Text(stringResource(R.string.mp_options)) }
            }
            if (feed.data == null || !enabled || feed.data?.pending == true) Text(stringResource(R.string.mp_warning))
        }
        item {
            val d = feed.data ?: return@item
            Panel(stringResource(R.string.wp_active, policyName(d))) {
                Text(stringResource(modeLabel(ChannelMode.valueOf(d.policy.getString("mode")))))
                Text(stringResource(routeLabel(WifiRoute.valueOf(d.policy.getString("route")))))
                if (d.policy.optBoolean("permission") && d.links[0].physical != "missing") IdentityHelp()
            }
            Spacer(Modifier.height(12.dp))
            Panel(stringResource(R.string.mp_combined)) {
                for (i in listOf(1, 0)) {
                    Text((if (i == 1) "↓ " else "↑ ") + units.rate(d.speed(i)),
                        style = MaterialTheme.typography.headlineMedium)
                }
            }
        }
        item {
            if (feed.data != null) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(60,300,900).forEachIndexed { i, seconds ->
                        FilterChip(period == seconds, { period = seconds }, {
                            Text(stringResource(listOf(R.string.mp_minute,R.string.mp_five,R.string.mp_fifteen)[i]))
                        })
                    }
                }
                val colors = palette()
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(R.string.mp_wifi,R.string.mp_mobile,R.string.mp_combined).forEachIndexed { i, label ->
                        val bit = 1 shl i
                        FilterChip(mask and bit != 0, { if (mask != bit) mask = mask xor bit },
                            { Text("● " + stringResource(label), color = colors[i]) })
                    }
                }
            }
        }
        item { feed.data?.let { BalancePanel(it.policy) } }
        item { feed.data?.let { RatePanel(it.policy) } }
        item {
            feed.data?.takeIf { it.policy.optBoolean("history") }?.let { d ->
                TextButton({ navigate("history") }) { Text(stringResource(R.string.sm_history)) }
                if (d.policy.optJSONObject("balance")?.optInt("Strategy") == 1) {
                    val end = d.now/1000
                    val series = remember(d.points,end,period) {
                        List(2) { i -> d.points.mapNotNull { p ->
                            p.rates.getOrNull(i+4)?.let { p.time/1000 to it }
                        }.toMap() }
                    }
                    SmartChart(3, series, end, period, true)
                }
            }
        }
        items(listOf(1,0)) { dir -> feed.data?.let { Plot(it, dir, period, mask, units) } }
        item { feed.data?.let { LatencyPlot(it.policy.optString("probes"), it.now, period) } }
        items(2) { i -> feed.data?.let { LinkCard(it, i, units) } }
        item { feed.data?.let { Distribution(it, units) } }
        item { feed.data?.let { Session(it, units) { feed.action = 1 } } }
    }
}

@Composable
private fun Plot(d: Dashboard, dir: Int, period: Int, mask: Int, units: Units) {
    val colors = palette()
    val span = period * 1000L
    val from = d.now - span
    val points = remember(d.points, period, from) { d.points.dropWhile { it.time < from } }
    val lines = listOf(2,0,1).filter { mask and (1 shl it) != 0 }
    fun value(point: MpPoint, line: Int) = if (line == 2) point.total(dir) else point.rates[2*line+dir]
    val top = points.maxOfOrNull { p -> lines.maxOf { value(p,it) } }?.coerceAtLeast(1.0) ?: 1.0
    var selected by remember(period) { mutableStateOf<Long?>(null) }
    val focus = points.firstOrNull { it.time == selected }
    val tap by rememberUpdatedState<(Float) -> Unit> { fraction ->
        val nearest = points.minByOrNull { abs(it.time - (from + fraction.toDouble()*span)) }
        selected = if (nearest?.time == selected) null else nearest?.time
    }
    Panel(stringResource(if (dir == 1) R.string.mp_download else R.string.mp_upload)) {
        Text(units.rate(top), style = MaterialTheme.typography.labelMedium)
        Canvas(Modifier.fillMaxWidth().height(148.dp).pointerInput(Unit) {
            detectTapGestures { tap(it.x / size.width) }
        }) {
            for (j in 0..4) {
                val y = j * size.height / 4
                drawLine(colors[2].copy(alpha = 0.15f), Offset(0f,y), Offset(size.width,y))
            }
            fun x(p: MpPoint) = (p.time - from).toFloat() / span * size.width
            for (line in lines) {
                val path = Path()
                var prev: Long? = null
                for (p in points) {
                    val y = size.height * (1 - value(p,line)/top).toFloat()
                    if (prev == null || p.time - prev > 2500) path.moveTo(x(p),y) else path.lineTo(x(p),y)
                    prev = p.time
                }
                drawPath(path, colors[line], style = Stroke(if (line == 2) 3.dp.toPx() else 1.6.dp.toPx()))
            }
            focus?.let { drawLine(colors[2], Offset(x(it),0f), Offset(x(it),size.height)) }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("−" + duration(span).takeLast(5))
            Text("−" + duration(span/2).takeLast(5))
            Text("0:00")
        }
        if (focus != null) {
            Text("−" + duration(d.now - focus.time).takeLast(5))
            for (line in lines) {
                val label = listOf(R.string.mp_wifi,R.string.mp_mobile,R.string.mp_combined)[line]
                Text(stringResource(label) + "  " + units.rate(value(focus,line)), color = colors[line])
            }
        }
    }
}

@Suppress("DEPRECATION")
private fun mobileType(): String = runCatching {
    val manager = SagerNet.application.getSystemService(TelephonyManager::class.java)
    when (if (android.os.Build.VERSION.SDK_INT >= 24) manager?.dataNetworkType else manager?.networkType) {
        TelephonyManager.NETWORK_TYPE_NR -> "5G"
        TelephonyManager.NETWORK_TYPE_LTE -> "LTE"
        TelephonyManager.NETWORK_TYPE_HSPAP, TelephonyManager.NETWORK_TYPE_HSPA, TelephonyManager.NETWORK_TYPE_UMTS -> "3G"
        TelephonyManager.NETWORK_TYPE_EDGE, TelephonyManager.NETWORK_TYPE_GPRS -> "2G"
        else -> ""
    }
}.getOrDefault("")

@Composable
private fun LinkCard(d: Dashboard, i: Int, units: Units) {
    val c = d.links[i]
    val f = c.fields
    var expanded by rememberSaveable { mutableStateOf(false) }
    val name = stringResource(if (i == 0) R.string.mp_wifi else R.string.mp_mobile)
    val identity = when {
        c.physical == "missing" -> ""
        i == 0 -> visibleWifiName(f[11])
        else -> remember(f[11],c.physical) { mobileType() }
    }
    val policy = d.policy
    val direct = i == 0 && policy.optString("route") == "DIRECT"
    val disabled = !policy.optBoolean(if (i == 0) "wifi" else "mobile")
    val mode = ChannelMode.valueOf(policy.getString("mode"))
    val primary = WifiPolicy(mode = mode).primary
    val preferred = policy.optInt("prefer", -1)
    val state = when {
        disabled -> R.string.wp_disabled
        i == 0 && policy.optBoolean("pending") -> R.string.mp_checking
        i == 0 && (policy.optBoolean("missing") || c.state == "unsupported") -> R.string.wp_missing
        direct && c.ready -> R.string.wp_direct
        c.ready -> R.string.mp_ready
        else -> mpLabel(c.state)
    }
    Panel(name) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(if (i == 0) R.drawable.mp_wifi_icon else R.drawable.ic_communication_phonelink_ring),
                null, Modifier.size(28.dp), tint = palette()[i])
            Spacer(Modifier.width(10.dp))
            Text(stringResource(state),
                color = if (c.ready) palette()[1] else MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.titleMedium)
        }
        if (identity.isNotBlank()) Text(identity)
        if (!direct) Text("VPN · " + policy.optString(if (i == 0) "custom" else "main"))
        if (primary >= 0) {
            Text(stringResource(if (i == primary) R.string.wp_primary else R.string.wp_backup))
            if (!disabled && c.ready && i != preferred) Text(stringResource(if (i == primary) R.string.wp_waiting else R.string.wp_hot))
        }
        Text(stringResource(R.string.mp_physical, stringResource(mpLabel(c.physical))))
        Text("↓ " + units.rate(d.rate(i*2+1)) + "   ↑ " + units.rate(d.rate(i*2)))
        Text(stringResource(R.string.mp_counts, f[1], units.bytes(c.up), units.bytes(c.down)))
        BalanceDetails(policy, i, expanded, disabled, c.ready, f[11].toLong())
        if (f[8] != "0") Text(stringResource(R.string.mp_wait, ((f[8].toLong()-System.currentTimeMillis()+999)/1000).coerceAtLeast(0)))
        if (expanded) {
            HorizontalDivider()
            val success = f[5].toLong()
            Text(stringResource(R.string.mp_history, if (success > 0) clock(success) else "—", f[9]))
            Text(stringResource(R.string.mp_generation, f[11]))
            if (f[6].isNotEmpty()) Text(stringResource(R.string.mp_error, stringResource(mpLabel(f[6])), f[7]))
        }
        TextButton(onClick = { expanded = !expanded }) {
            Text(stringResource(if (expanded) R.string.mp_less else R.string.mp_details))
        }
    }
}

@Composable
private fun Distribution(d: Dashboard, units: Units) {
    val wifi = d.links.first()
    val total = d.links.sumOf { it.up + it.down }
    val count = d.links.sumOf { it.active }
    val colors = palette()
    Panel(stringResource(R.string.mp_split)) {
        for (volume in listOf(true,false)) {
            val divisor = if (volume) total else count
            val a = if (volume) wifi.up + wifi.down else wifi.active
            val pct = mpShare(a,divisor)
            Text(if (volume) stringResource(R.string.mp_total, units.bytes(total)) else stringResource(R.string.mp_active,count))
            Canvas(Modifier.fillMaxWidth().height(12.dp)) {
                val x = size.width * pct.toFloat()/100
                drawRect(if (divisor == 0L) colors[2].copy(alpha = 0.12f) else colors[1])
                drawRect(colors[0], size = Size(x,size.height))
            }
            Text(stringResource(R.string.mp_wifi) + " %.1f%%".format(pct) + "   " +
                stringResource(R.string.mp_mobile) + " %.1f%%".format(mpShare(divisor-a,divisor)))
        }
    }
}

@Composable
private fun Session(d: Dashboard, units: Units, reset: () -> Unit) {
    val elapsed = d.now - d.epoch
    Panel(stringResource(R.string.mp_stats)) {
        Text(stringResource(R.string.mp_duration, duration(d.now-d.start)))
        if (d.start != d.epoch) Text(stringResource(R.string.mp_window,duration(elapsed)))
        for (i in listOf(1,0)) {
            val bytes = d.links.sumOf { if (i == 1) it.down else it.up }
            Text((if (i == 1) "↓ " else "↑ ") + units.bytes(bytes), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.mp_peak, units.rate(d.peaks[i]), units.rate(bytes*8.0/elapsed.coerceAtLeast(1))))
        }
        d.links.forEachIndexed { i, link ->
            Text(stringResource(R.string.mp_availability, stringResource(if (i == 0) R.string.mp_wifi else R.string.mp_mobile),
                duration(link.fields[12].toLong()), link.fields[13]))
        }
        TextButton(onClick = reset) { Text(stringResource(R.string.mp_reset)) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Events(feed: Feed, navigate: (String) -> Unit) {
    var filter by rememberSaveable { mutableIntStateOf(0) }
    var auto by rememberSaveable { mutableStateOf(true) }
    val context = LocalContext.current
    val list = rememberLazyListState()
    val log = feed.data?.log.orEmpty()
    val rows = remember(log, filter, Locale.getDefault()) {
        log.filter { line ->
            when (filter) {
                1 -> "Wi-Fi" in line || "balance " in line && line.endsWith("0")
                2 -> "Cellular" in line || "balance " in line && line.endsWith("1")
                3 -> listOf(" retry ", " unsupported ", " denied ", "No available", "_timeout", "phase unavailable", "phase limit").any(line::contains)
                4 -> listOf("unvalidated", "suspended", "missing", " fallback ", "balance fallback", "balance degraded").any(line::contains)
                else -> true
            }
        }.map { line ->
            val tokens = line.split(' ').filter { it.isNotBlank() }
            val label = when (tokens.getOrNull(1)) {
                "Wi-Fi" -> R.string.mp_wifi
                "Cellular" -> R.string.mp_mobile
                "balance" -> balanceLabel(tokens[2])
                "phase" -> phaseLabel(tokens.last())
                "policy" -> when (tokens.last()) {
                    "authorized" -> R.string.wp_authorized
                    "revoked" -> R.string.wp_revoked
                    "changed" -> R.string.wp_changed
                    "matched" -> R.string.wp_matched
                    "released" -> R.string.wp_released
                    "standby" -> R.string.wp_hot
                    "failover" -> R.string.wp_failover
                    "restored" -> R.string.wp_restored
                    "unavailable" -> R.string.wp_missing
                    else -> R.string.wp_default
                }
                "VPN" -> R.string.mp_ready
                else -> R.string.mp_none
            }
            buildString {
                append(clock(tokens.first().toLong()))
                append(" · ").append(context.getString(label))
                if (tokens[1] == "balance") {
                    if (tokens[2].endsWith("0")) append(" · Wi-Fi")
                    if (tokens[2].endsWith("1")) append(" · ").append(context.getString(R.string.mp_mobile))
                    if (tokens[2] == "weight" && tokens.size == 6) {
                        append(" · Wi-Fi ").append(tokens[3]).append("% → ").append(tokens[4]).append("% · ")
                        append(context.getString(reasonLabel(tokens[5])))
                    }
                } else if (tokens.size >= 6) {
                    append(" · ").append(context.getString(mpLabel(tokens[2])))
                    append(" · ").append(context.getString(R.string.mp_generation, tokens[3].substringAfter('=')))
                    append(" · ").append(context.getString(mpLabel(tokens[4])))
                    if (tokens.size >= 7) append(" · ").append(context.getString(R.string.mp_error,
                        context.getString(mpLabel(tokens[5])), tokens.last().substringAfter('=')))
                }
            }
        }
    }
    LaunchedEffect(rows,auto) { if (auto && rows.isNotEmpty()) list.scrollToItem(rows.lastIndex) }
    Column(Modifier.padding(12.dp)) {
        Column {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(R.string.mp_all,R.string.mp_wifi,R.string.mp_mobile,R.string.mp_errors,R.string.mp_warnings).forEachIndexed { i, id ->
                    FilterChip(filter == i, { filter = i }, { Text(stringResource(id)) })
                }
            }
            FlowRow {
                TextButton(onClick = {
                    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("MultiPath", rows.joinToString("\n")))
                }) { Text(stringResource(R.string.mp_copy)) }
                TextButton({ navigate("resources") }) { Text(stringResource(R.string.sm_resources)) }
                TextButton(onClick = { feed.action = 2 }) { Text(stringResource(R.string.mp_clear)) }
                FilterChip(auto, { auto = !auto }, { Text(stringResource(R.string.mp_scroll)) })
            }
            if (rows.isEmpty()) Text(stringResource(R.string.mp_empty))
        }
        LazyColumn(state = list, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                val values = feed.data?.policy?.optString("timing").orEmpty().split(',')
                if (values.size == 11) {
                    val labels = stringArrayResource(R.array.mr_metrics)
                    labels.forEachIndexed { index, name ->
                        val value = values[index]
                        Text(name + " · " + when {
                            value == "-1" -> "—"
                            index < 6 -> stringResource(R.string.mr_ms, value)
                            else -> value
                        })
                    }
                }
            }
            items(rows) { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TimeoutChoices(label: Int, options: List<Int>, value: Int, select: (Int) -> Unit) {
    Column {
        Text(stringResource(label))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            options.forEach { seconds ->
                FilterChip(value == seconds, { select(seconds) }, {
                    Text(if (seconds == 0) stringResource(R.string.mp_disabled) else stringResource(R.string.mr_seconds, seconds))
                })
            }
        }
    }
}

@Composable
private fun Options(done: () -> Unit) {
    val scope = rememberCoroutineScope()
    var saved by rememberSaveable { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (saved == null) {
            saved = withContext(Dispatchers.IO) {
                runCatching { WifiRules.read().single { it.default }.global.encode() }.getOrNull()
            }
            failed = saved == null
        }
    }
    var startup by rememberSaveable { mutableIntStateOf(DataStore.mpStartup) }
    var recovery by rememberSaveable { mutableIntStateOf(DataStore.mpRecovery) }
    var hosts by rememberSaveable { mutableStateOf(DataStore.mpProbeHosts) }
    val valid = hosts.isBlank() || hosts.lowercase().split(',', ' ', '\n').filter { it.isNotBlank() }.distinct().let { values ->
        values.size in 2..3 && values.all { it.length <= 253 && Regex("""[a-z0-9]([a-z0-9-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+""").matches(it) }
    }
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item {
            val settings = saved?.let { BalanceSettings.decode(it) }
            if (settings != null) BalanceEditor(settings, true) { saved = it?.encode() }
            else if (!failed) CircularProgressIndicator()
            if (failed) Text(stringResource(R.string.wp_error))
        }
        item {
            saved?.let { BalanceSettings.decode(it) }?.let { settings ->
                RateEditor(settings.limiter) { saved = settings.copy(limiter=it).encode() }
            }
        }
        item { Text(stringResource(R.string.mp_hosts)) }
        item { OutlinedTextField(hosts, { hosts = it }, Modifier.fillMaxWidth(), isError = !valid) }
        item { Text(stringResource(R.string.mr_options), style = MaterialTheme.typography.titleLarge) }
        item { TimeoutChoices(R.string.mr_start, startupOptions, startup) { startup = it } }
        item { TimeoutChoices(R.string.mr_recover, recoveryOptions, recovery) { recovery = it } }
        item { Text(stringResource(R.string.mr_hint)) }
        item { Text(stringResource(R.string.mp_restart)) }
        item {
            Button(onClick = {
                saving = true
                scope.launch {
                    failed = withContext(Dispatchers.IO) {
                        runCatching {
                            saved?.let { WifiRules.setGlobal(requireNotNull(BalanceSettings.decode(it))) }
                            if (DataStore.mpProbeHosts != hosts.trim()) DataStore.mpProbeHosts = hosts.trim()
                            if (DataStore.mpStartup != startup) DataStore.mpStartup = startup
                            if (DataStore.mpRecovery != recovery) DataStore.mpRecovery = recovery
                        }.isFailure
                    }
                    saving = false
                    if (!failed) done()
                }
            }, enabled = valid && !saving && saved?.let { BalanceSettings.decode(it)?.limiter?.valid } == true) { Text(stringResource(R.string.mp_save)) }
        }
    }
}

@Composable
private fun policyName(data: Dashboard?): String = when {
    data == null -> stringResource(R.string.mp_off)
    data.policy.optBoolean("default") -> stringResource(R.string.wp_default)
    else -> data.policy.optString("name")
}

private fun phaseLabel(code: String) = when (code) {
    "starting" -> R.string.mr_starting
    "checking" -> R.string.mr_checking
    "degraded" -> R.string.mr_degraded
    "blocked" -> R.string.mr_blocked
    "recovering" -> R.string.mr_recovering
    "stopped" -> R.string.mr_stopped
    "resolved" -> R.string.mr_resolved
    "init0" -> R.string.mr_init0
    "init1" -> R.string.mr_init1
    "waiting" -> R.string.mr_waiting
    "first" -> R.string.mr_first
    "complete" -> R.string.mr_complete
    "start_timeout" -> R.string.mr_start_timeout
    "recover_timeout" -> R.string.mr_recover_timeout
    "restored" -> R.string.mr_restored
    "limit" -> R.string.mr_limit
    "unavailable" -> R.string.mr_unavailable
    else -> R.string.mp_none
}
