package io.nekohasekai.sagernet.ui.compose

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.bg.*
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun Choices(options: List<String>, selected: Int, change: (Int) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        options.forEachIndexed { i, label ->
            FilterChip(i == selected, { change(i) }, { Text(label) })
        }
    }
}

@Composable
internal fun BalanceEditor(value: BalanceSettings?, global: Boolean, update: (BalanceSettings?) -> Unit) {
    val strategies = stringArrayResource(R.array.mb_strategies)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(R.string.mb_title), style = MaterialTheme.typography.titleLarge)
        Text(stringResource(R.string.mb_strategy))
        if (!global) FilterChip(value == null, { update(null) }, { Text(stringResource(R.string.mb_inherit)) })
        Choices(strategies.toList(), value?.strategy?.ordinal ?: -1) {
            update((value ?: BalanceSettings()).copy(strategy = Strategy.entries[it]))
        }
        val c = value ?: return@Column
        Text(stringArrayResource(R.array.mb_help)[c.strategy.ordinal])
        if (c.strategy == Strategy.WEIGHTED) {
            Text("Wi-Fi ${c.wifi}% · " + stringResource(R.string.mp_mobile) + " ${100-c.wifi}%")
            Slider(c.wifi.toFloat(), { update(c.copy(wifi = it.roundToInt())) }, valueRange = 1f..99f, steps = 97)
        }
        if (c.strategy == Strategy.ADAPTIVE) {
            Text(stringResource(R.string.mb_preset))
            Choices(stringArrayResource(R.array.mb_presets).toList(), c.preset.ordinal) {
                update(c.copy(preset = Preset.entries[it]))
            }
            if (global) {
                var advanced by rememberSaveable { mutableStateOf(false) }
                TextButton({ advanced = !advanced }) { Text(stringResource(R.string.sm_advanced)) }
                if (advanced) {
                    Text(stringResource(R.string.sm_legacy))
                    stringArrayResource(R.array.sm_options).forEachIndexed { i, label ->
                        if (i == 0 || i == 4 || c.flags and 1 != 0 && (i != 2 || c.flags and 2 != 0)) {
                            FilterChip(if (i == 4) c.history else c.flags and (1 shl i) != 0, {
                                update(if (i == 4) c.copy(history = !c.history) else c.copy(flags = c.flags xor (1 shl i)))
                            }, { Text(label) })
                        }
                    }
                    if (c.flags and 1 != 0) {
                        Text(stringResource(R.string.sm_pref))
                        Choices(stringArrayResource(R.array.sm_prefs).toList(), c.preference) { update(c.copy(preference = it)) }
                    }
                    TextButton({ update(c.copy(flags = 15, preference = 0, history = true)) }) { Text(stringResource(R.string.mb_reset)) }
                }
                Text(stringResource(R.string.mb_floor) + " · ${c.minimum}%")
                Slider(c.minimum.toFloat(), { update(c.copy(minimum = it.roundToInt())) }, valueRange = 1f..49f, steps = 47)
            }
        }
        if (global && c.strategy in listOf(Strategy.ADAPTIVE, Strategy.LOWEST_LATENCY)) {
            Text(stringResource(R.string.mb_interval))
            val seconds = listOf(60, 30, 10)
            Choices(stringArrayResource(R.array.mb_intervals).toList(), seconds.indexOf(c.interval)) {
                update(c.copy(interval = seconds[it]))
            }
            Text(stringResource(R.string.mb_energy))
        }
        if (global) TextButton(onClick = { update(BalanceSettings(limiter=c.limiter)) }) { Text(stringResource(R.string.mb_reset)) }
    }
}

internal fun reasonLabel(reason: String) = when (reason) {
    "rate" -> R.string.mb_rate
    "delay" -> R.string.mb_delay
    "jitter" -> R.string.mb_jitter
    "reliability" -> R.string.mb_reliable
    "load" -> R.string.mb_load
    "availability" -> R.string.mb_availability
    "policy" -> R.string.mb_policy
    "rotation" -> R.string.mb_rotation
    "manual" -> R.string.mb_manual
    "tie", "equal" -> R.string.mb_tie
    else -> R.string.mb_collect
}

internal fun balanceLabel(code: String) = when (code) {
    "strategy" -> R.string.mb_changed
    "preset" -> R.string.mb_changed_preset
    "manual" -> R.string.mb_manual
    "samples" -> R.string.mb_samples
    "adaptive" -> R.string.mb_adaptive
    "fallback" -> R.string.mb_fallback
    "weight" -> R.string.mb_weight
    "excluded" -> R.string.mb_excluded
    "degraded0", "degraded1" -> R.string.mb_degraded
    "recovered0", "recovered1" -> R.string.mb_recovered
    else -> when (code.trimEnd('0','1')) {
        "saving" -> R.string.sm_saving
        "awake" -> R.string.sm_awake
        "direction" -> R.string.sm_direction
        "loaded" -> R.string.sm_loaded_event
        "baseline" -> R.string.sm_baseline
        "suspect" -> R.string.sm_suspect
        "confirmed" -> R.string.sm_confirmed
        "severe" -> R.string.sm_severe
        "healing" -> R.string.sm_healing
        "healed" -> R.string.sm_healed
        "confidence" -> R.string.sm_confidence
        "rlon" -> R.string.rl_on
        "rloff" -> R.string.rl_off
        "rlmanual" -> R.string.rl_manual
        "rlapplied" -> R.string.rl_applied
        "rlraised" -> R.string.rl_raised
        "rllowered" -> R.string.rl_lowered
        "rlreleased" -> R.string.rl_released
        "rlexcluded" -> R.string.rl_excluded
        "rlexpired" -> R.string.rl_expired
        else -> R.string.mb_invalid
    }
}

@Composable
internal fun BalancePanel(policy: JSONObject) {
    val b = policy.optJSONObject("balance") ?: return
    val channels = b.optJSONArray("Channels") ?: return
    val strategy = b.optInt("Strategy",-1).takeIf { it in Strategy.entries.indices } ?: return
    if ((0..1).any { channels.optJSONObject(it)?.optInt("Weight",-1) !in 0..100 }) return
    val colors = palette()
    val preset = if (strategy == Strategy.ADAPTIVE.ordinal) " · " + stringArrayResource(R.array.mb_presets)[b.optInt("Preset",1).coerceIn(0,2)] else ""
    val title = if (policy.getString("mode") == ChannelMode.AGGREGATION.name)
        stringArrayResource(R.array.mb_strategies)[strategy] + preset else stringResource(R.string.mb_policy)
    Panel(title) {
        val wifi = channels.getJSONObject(0)
        val cell = channels.getJSONObject(1)
        val w = wifi.getInt("Weight")
        val m = cell.getInt("Weight")
        Text(stringResource(R.string.mb_assigned))
        Text("Wi-Fi $w% · " + stringResource(R.string.mp_mobile) + " $m%")
        Canvas(Modifier.fillMaxWidth().height(10.dp)) {
            drawRect(if (w+m == 0) colors[2].copy(alpha = .15f) else colors[1])
            drawRect(colors[0], size = Size(size.width*w/100f, size.height))
        }
        val a = wifi.optLong("New",-1)
        val c = cell.optLong("New",-1)
        Text(stringResource(R.string.mb_new) + " · " + if (a < 0 || c < 0 || a+c == 0L) "—" else
            "Wi-Fi ${mpShare(a,a+c).roundToInt()}% ($a) · " + stringResource(R.string.mp_mobile) + " ${100-mpShare(a,a+c).roundToInt()}% ($c)")
        Text(stringResource(reasonLabel(b.optString("Reason"))))
        if (strategy == 1 && w+m == 100) WhyWeights(b, w)
        Text(stringResource(R.string.mb_note), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun BalanceDetails(policy: JSONObject, i: Int, expanded: Boolean, disabled: Boolean, ready: Boolean, generation: Long) {
    val b = policy.optJSONObject("balance") ?: return
    val q = channelMetrics(policy, i, generation) ?: return
    val n = q.optInt("Count")
    val score = q.optInt("Score",-1)
    val labels = stringArrayResource(R.array.mb_metrics)
    val none = "—"
    fun number(key: String) = probeText(q.optDouble(key, Double.NaN))
    val ms = stringResource(R.string.mb_ms)
    fun time(key: String, min: Int = 1) = if (n < min) none else number(key) + " " + ms
    Text(labels[0] + " · " + time("Last") + "   " + labels[1] + " · " + time("Jitter", 2))
    Text(stringArrayResource(R.array.sm_detail)[15] + " · " + (if (score < 0) none else "$score/100") + "   " + labels[3] + " · " + (q.optInt("Weight",-1).takeIf { it in 0..100 }?.let { "$it%" } ?: none))
    Text(labels[4] + " · " + if (n == 0 || q.optInt("Age",-1)<0) none else stringResource(R.string.mr_seconds, q.getInt("Age")))
    SmartDetails(policy, q, i, expanded, ready)
    if (!expanded) return
    Text(labels[5] + " · " + time("Mean"))
    Text(labels[6] + " · " + time("Min") + " / " + time("Max") + " ($n)")
    val rates = if (q.optInt("Samples") < 3 || q.optInt("RateAge",31) > 30) none else "↓ " + number("Down") + "  ↑ " + number("Up") + " " + stringResource(R.string.mb_mbps)
    Text(labels[7] + " · " + rates)
    val good = q.optLong("Success")
    val total = good + q.optLong("Failure")
    Text(labels[8] + " · " + if (total == 0L) none else probeText(mpShare(good,total)) + "%")
    Text(labels[9] + " · " + q.optString("Streak",none))
    Text(labels[10] + " · " + if (score < 0 || !q.has("Confidence")) none else q.optInt("Confidence").toString() + "%")
    Text(stringResource(when {
        disabled -> R.string.wp_disabled
        !ready -> R.string.mb_availability
        else -> reasonLabel(b.optString("Reason"))
    }))
    Text(stringResource(R.string.mb_score), style = MaterialTheme.typography.bodySmall)
}

private data class ProbePoint(val channel: Int, val time: Long, val ms: Float)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LatencyPlot(raw: String, now: Long, period: Int) {
    var visible by rememberSaveable { mutableIntStateOf(3) }
    var focus by remember(period) { mutableStateOf<ProbePoint?>(null) }
    val colors = palette()
    val span = period * 1000L
    val from = now - span
    val series = remember(raw) {
        raw.split('|').filter(String::isNotEmpty).map {
            val f = it.split(',')
            ProbePoint(f[0].toInt(), f[1].toLong(), f[2].toFloat())
        }
    }
    val points = series.filter { it.time in from..now && visible and (1 shl it.channel) != 0 }
    val top = (points.maxOfOrNull { it.ms } ?: 1f) * 1.12f
    val labels = listOf(stringResource(R.string.mp_wifi), stringResource(R.string.mp_mobile))
    val ms = stringResource(R.string.mb_ms)
    val tap by rememberUpdatedState<(Float, Float) -> Unit> { x, y ->
        focus = points.minByOrNull { abs((it.time-from).toFloat()/span-x) + .25f*abs(1-it.ms/top-y) }
    }
    Panel(stringResource(R.string.mb_latency)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            labels.forEachIndexed { i, label ->
                val bit = 1 shl i
                FilterChip(visible and bit != 0, { if (visible != bit) visible = visible xor bit },
                    { Text("● $label", color = colors[i]) })
            }
        }
        if (points.isEmpty()) Text(stringResource(R.string.mb_collect)) else {
            Text(probeText(top.toDouble()) + " " + ms)
            Canvas(Modifier.fillMaxWidth().height(128.dp).pointerInput(Unit) {
                detectTapGestures { tap(it.x/size.width, it.y/size.height) }
            }) {
                for (j in 0..4) {
                    val y = j*size.height/4
                    drawLine(colors[2].copy(alpha = .15f), Offset(0f,y), Offset(size.width,y))
                }
                for (p in points) {
                    val at = Offset((p.time-from).toFloat()/span*size.width, (1-p.ms/top)*size.height)
                    drawCircle(colors[p.channel], if (p == focus) 6.dp.toPx() else 3.dp.toPx(), at)
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("−" + stringResource(R.string.mr_seconds, period))
                Text("0")
            }
            focus?.takeIf { it in points }?.let {
                Text(labels[it.channel] + " · " + probeText(it.ms.toDouble()) + " " + ms +
                    " · −" + stringResource(R.string.mr_seconds, ((now-it.time)/1000).toInt()))
            }
        }
    }
}
