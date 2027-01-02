package io.nekohasekai.sagernet.ui.compose

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.bg.*
import org.json.JSONObject

@Composable
internal fun RateEditor(c: RateSettings, update: (RateSettings) -> Unit) {
    val l = stringArrayResource(R.array.rl_limits)
    val modes = stringArrayResource(R.array.rl_mode)
    val names = listOf(l[2],stringResource(R.string.mp_wifi),stringResource(R.string.mp_mobile))
    Panel(stringResource(R.string.rl_title)) {
        FilterChip(c.mode!=0,{ update(c.copy(mode=if (c.mode==0) 2 else 0)) },{ Text(stringResource(R.string.rl_enable)) })
        if (c.mode==0) return@Panel
        Text(stringResource(R.string.rl_help))
        Text(l[5])
        Choices(modes.drop(1),c.mode-1) { update(c.copy(mode=it+1)) }
        if (c.mode==2) {
            Text(stringResource(R.string.mb_preset))
            Choices(stringArrayResource(R.array.mb_presets).toList(),c.preset) { update(c.copy(preset=it)) }
        }
        for (d in 0..1) {
            FilterChip(c.enabled(d),{
                update(if (d==0) c.copy(down=!c.down) else c.copy(up=!c.up))
            },{ Text(l[d]) })
            if (c.mode==1 && c.enabled(d)) {
                for (j in 0..2) {
                    val i = 2*j+d
                    OutlinedTextField(c.rates[i],{ input ->
                        val normalized = input.replace(',','.')
                        if (normalized.length<=14 && normalized.matches(Regex("[0-9]*[.]?[0-9]*")))
                            update(c.copy(rates=c.rates.toMutableList().apply { set(i,normalized) }))
                    },Modifier.fillMaxWidth(),singleLine=true,isError=!c.valid(i),
                        label={ Text(names[j]+" · "+l[d]) }, supportingText={ Text(l[4]) },
                        keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal))
                }
            }
        }
        if (!c.up && !c.down) Text(l[16],color=MaterialTheme.colorScheme.error)
        TextButton({ update(RateSettings()) }) { Text(stringResource(R.string.mb_reset)) }
    }
}

@Composable
internal fun RatePanel(policy: JSONObject) {
    val data = policy.optJSONObject("balance")?.optJSONObject("Limiter") ?: return
    val mode = data.optInt("Mode")
    if (mode !in 1..2) return
    val labels = stringArrayResource(R.array.rl_limits)
    val states = stringArrayResource(R.array.rl_states)
    val reasons = stringArrayResource(R.array.rl_reasons)
    val unit = stringResource(R.string.mb_mbps)
    var expanded by rememberSaveable { mutableStateOf(false) }
    Panel(stringResource(R.string.rl_title)) {
        Text(stringArrayResource(R.array.rl_mode)[mode] + if (mode==2) " · "+stringArrayResource(R.array.mb_presets)[data.optInt("Preset").coerceIn(0,2)] else "")
        for (i in 0..1) {
            val channel = data.optJSONArray("Channels")?.optJSONArray(i) ?: continue
            Text(stringResource(if (i==0) R.string.mp_wifi else R.string.mp_mobile),style=MaterialTheme.typography.titleMedium)
            for (d in 0..1) {
                val r = channel.optJSONObject(d) ?: continue
                val x = r.optDouble("Applied")
                Text((if (d==0) "↓ " else "↑ ") + (if (x>0) probeText(x)+" "+unit else labels[3]) + " · " + states[r.optInt("State").coerceIn(0,8)])
                if (!expanded) continue
                val confidence = r.optDouble("Confidence")
                Text(labels[6]+" · "+if (confidence>0) probeText(r.optDouble("Capacity"))+" "+unit else "—")
                Text(labels[8]+" · "+probeText(r.optDouble("Observed"))+" "+unit)
                Text(labels[11]+" · "+probeText(100*confidence)+"%")
                if (x>0) {
                    Text(labels[9]+" · "+probeText(r.optDouble("Utilization")*100)+"%")
                    if (r.optBoolean("Saturated")) Text(labels[10])
                    if (r.optBoolean("Bound")) Text(labels[15])
                }
                Text(reasons[r.optInt("Reason").coerceIn(0,6)])
                for ((j,key) in listOf("Age","Cooldown","Seconds").withIndex())
                    Text(labels[12+j]+" · "+(r.optLong(key,-1).takeIf { it>=0 }?.toString() ?: "—"))
            }
        }
        TextButton({ expanded=!expanded }) { Text(stringResource(if (expanded) R.string.mp_less else R.string.mp_details)) }
    }
}
