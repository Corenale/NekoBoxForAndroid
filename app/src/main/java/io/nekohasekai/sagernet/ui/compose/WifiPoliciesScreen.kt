package io.nekohasekai.sagernet.ui.compose

import androidx.lifecycle.repeatOnLifecycle
import android.Manifest
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.bg.*
import io.nekohasekai.sagernet.database.AppData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

internal fun routeLabel(route: WifiRoute) = when (route) {
    WifiRoute.SAME_AS_MOBILE -> R.string.wp_same
    WifiRoute.CUSTOM_PROFILE -> R.string.wp_custom
    WifiRoute.DIRECT -> R.string.wp_direct
}
internal fun modeLabel(mode: ChannelMode) = when (mode) {
    ChannelMode.AGGREGATION -> R.string.wp_both
    ChannelMode.WIFI_ONLY -> R.string.wp_wifi
    ChannelMode.MOBILE_ONLY -> R.string.wp_cell
    ChannelMode.WIFI_PREFERRED -> R.string.wp_wifi_first
    ChannelMode.MOBILE_PREFERRED -> R.string.wp_cell_first
}

@Composable
internal fun WifiPoliciesScreen(active: String) {
    var rules by remember { mutableStateOf<List<WifiPolicy>?>(null) }
    var edit by remember { mutableStateOf<WifiPolicy?>(null) }
    var current by remember { mutableStateOf(WifiIdentity()) }
    var failure by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        current = WifiRules.identity()
    }
    LaunchedEffect(Unit) {
        rules = withContext(Dispatchers.IO) { runCatching { WifiRules.read() }.getOrNull() }
        failure = rules == null
    }
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    LaunchedEffect(owner, edit) {
        if (edit == null) owner.lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) {
            while (true) {
                current = withContext(Dispatchers.IO) { WifiRules.identity() }
                delay(2000)
            }
        }
    }
    fun save(next: List<WifiPolicy>) {
        if (busy) return
        busy = true
        scope.launch {
            failure = !withContext(Dispatchers.IO) { runCatching { WifiRules.save(next) }.isSuccess }
            if (!failure) { rules = next; edit = null }
            busy = false
        }
    }
    BackHandler(edit != null) { edit = null }
    val list = rules
    val selected = edit
    if (list == null) {
        if (failure) Text(stringResource(R.string.wp_error)) else CircularProgressIndicator()
    } else if (selected != null) {
        PolicyEditor(selected, failure, { edit = null }) { updated ->
            save(if (list.any { it.id == updated.id }) list.map { if (it.id == updated.id) updated else it } else list + updated)
        }
    } else {
        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                Text(current.ssid.ifBlank { stringResource(R.string.wp_unknown) }, style = MaterialTheme.typography.titleLarge)
                if (current.hasMac) Text(current.bssid)
                Text(stringResource(R.string.wp_active, active))
                if (failure) Text(stringResource(R.string.wp_error))
                if (!current.known || !current.hasMac) {
                    Text(stringResource(R.string.wp_permission))
                    TextButton(onClick = { permission.launch(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)) }) {
                        Text(stringResource(R.string.wp_request))
                    }
                }
                Button(enabled = current.known, onClick = {
                    edit = WifiPolicy(UUID.randomUUID().toString(), current.ssid, current.ssid,
                        if (current.hasMac) setOf(current.bssid) else emptySet())
                }) { Text(stringResource(R.string.wp_add)) }
                TextButton(onClick = { edit = WifiPolicy(id = UUID.randomUUID().toString()) }) {
                    Text(stringResource(R.string.wp_manual))
                }
            }
            items(list, key = { it.id }) { r ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp)) {
                        Text(if (r.default) stringResource(R.string.wp_default) else r.name, style = MaterialTheme.typography.titleMedium)
                        if (!r.default) Text(r.ssid)
                        Text(stringResource(routeLabel(r.route)) + " · " + stringResource(modeLabel(r.mode)))
                        if (!r.default) Switch(r.enabled, { on -> save(list.map { if (it.id == r.id) it.copy(enabled = on) else it }) }, enabled = !busy)
                        TextButton(onClick = { edit = r }) { Text(stringResource(R.string.wp_edit)) }
                        if (!r.default) TextButton(onClick = { save(list - r) }, enabled = !busy) { Text(stringResource(R.string.wp_delete)) }
                    }
                }
            }
        }
    }
}

private data class Choice(val id: Long, val group: String, val name: String)

@Composable
private fun PolicyEditor(original: WifiPolicy, failure: Boolean, cancel: () -> Unit, save: (WifiPolicy) -> Unit) {
    var r by remember { mutableStateOf(original) }
    var macs by remember { mutableStateOf(r.macs.joinToString(", ")) }
    var seconds by remember { mutableStateOf(r.seconds.toString()) }
    var query by remember { mutableStateOf("") }
    var choices by remember { mutableStateOf(emptyList<Choice>()) }
    LaunchedEffect(r.route) {
        if (r.route == WifiRoute.CUSTOM_PROFILE) choices = withContext(Dispatchers.IO) {
            val groups = AppData.groups.allGroups().associate { it.id to it.displayName() }
            AppData.profiles.getAll().filter { it.mpCompatible() }.map {
                Choice(it.id, groups[it.groupId].orEmpty(), it.mpName())
            }.sortedBy { it.group }
        }
    }
    val matches = remember(choices, query) {
        val term = query.trim()
        choices.asSequence().filter { "${it.group} ${it.name}".contains(term, true) }.take(20).toList()
    }
    val addresses = macs.split(',', ' ', '\n').filter { it.isNotEmpty() }.map { it.lowercase() }.toSet()
    val valid = (r.default || (r.name.isNotBlank() && r.ssid.isNotBlank())) && addresses.all(::validMac) &&
        seconds.toIntOrNull() in 0..600 && (r.route != WifiRoute.DIRECT || r.trusted && !r.default) &&
        (r.route != WifiRoute.CUSTOM_PROFILE || choices.any { it.id == r.profile })
    LazyColumn(contentPadding = PaddingValues(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!r.default) item {
            OutlinedTextField(r.name, { r = r.copy(name = it.take(80)) }, label = { Text(stringResource(R.string.wp_name)) }, singleLine = true)
            OutlinedTextField(r.ssid, { r = r.copy(ssid = it.take(64), trusted = false) }, label = { Text("SSID") }, singleLine = true)
            OutlinedTextField(macs, { macs = it.take(1024); r = r.copy(trusted = false) },
                label = { Text(stringResource(R.string.wp_macs)) }, isError = !addresses.all(::validMac))
        }
        item {
            Text(stringResource(R.string.wp_route), style = MaterialTheme.typography.titleMedium)
            WifiRoute.entries.filter { !r.default || it != WifiRoute.DIRECT }.forEach { route ->
                FilterChip(r.route == route, { r = r.copy(route = route, trusted = false) }, { Text(stringResource(routeLabel(route))) })
                Spacer(Modifier.height(2.dp))
            }
            if (r.route == WifiRoute.DIRECT) {
                Text(stringResource(R.string.wp_warning), color = MaterialTheme.colorScheme.error)
                FilterChip(r.trusted, { r = r.copy(trusted = !r.trusted) }, { Text(stringResource(R.string.wp_trust)) })
            }
        }
        if (r.route == WifiRoute.CUSTOM_PROFILE) {
            item {
                Text(choices.find { it.id == r.profile }?.name ?: stringResource(R.string.wp_missing))
                OutlinedTextField(query, { query = it }, label = { Text(stringResource(R.string.wp_search)) }, singleLine = true)
            }
            items(matches) { choice ->
                FilterChip(r.profile == choice.id, { r = r.copy(profile = choice.id); query = "" },
                    { Text("${choice.group} · ${choice.name}") })
            }
        }
        item {
            Text(stringResource(R.string.wp_mode), style = MaterialTheme.typography.titleMedium)
            ChannelMode.entries.forEach { mode ->
                FilterChip(r.mode == mode, { r = r.copy(mode = mode) }, { Text(stringResource(modeLabel(mode))) })
                Spacer(Modifier.height(2.dp))
            }
            if (r.mode == ChannelMode.AGGREGATION) {
                BalanceEditor(r.balance, false) { r = r.copy(balance = it) }
            }
            if (r.mode == ChannelMode.WIFI_ONLY) {
                Text(stringResource(R.string.wp_loss))
                FilterChip(r.blockLoss, { r = r.copy(blockLoss = !r.blockLoss) },
                    { Text(stringResource(if (r.blockLoss) R.string.wp_block else R.string.wp_return)) })
            }
            if (r.primary >= 0) {
                Text(stringResource(R.string.wp_reserve))
                FilterChip(r.hot, { r = r.copy(hot = !r.hot) }, { Text(stringResource(if (r.hot) R.string.wp_hot else R.string.wp_eco)) })
                OutlinedTextField(seconds, { seconds = it }, label = { Text(stringResource(R.string.wp_delay)) }, singleLine = true)
            }
            if (failure) Text(stringResource(R.string.wp_error))
            Button(enabled = valid, onClick = { save(r.copy(macs = addresses, seconds = seconds.toInt(), trusted = r.route == WifiRoute.DIRECT && r.trusted)) }) {
                Text(stringResource(R.string.mp_save))
            }
            TextButton(onClick = cancel) { Text(stringResource(android.R.string.cancel)) }
        }
    }
}
