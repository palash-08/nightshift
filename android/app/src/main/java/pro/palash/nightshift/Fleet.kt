package pro.palash.nightshift

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

private val MONITOR_NAME_RE = Regex("^[a-zA-Z0-9][a-zA-Z0-9 _.:/()%-]{0,47}$")

data class NewMonitor(
    val name: String, val kind: String, val target: String, val interval: Int,
    val threshold: Double?, val mount: String?,
)

internal fun clockTime(ms: Long): String = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(ms))

@Composable
internal fun Gauge(label: String, percent: Double?, tone: Color, pressure: Boolean = false) {
    val color = when {
        percent == null -> Faint
        pressure && percent >= 90 -> Rose
        pressure && percent >= 75 -> Amber
        else -> tone
    }
    val fraction by animateFloatAsState(((percent ?: 0.0) / 100).toFloat().coerceIn(0f, 1f), label = label)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(label, Modifier.widthIn(min = if (pressure) 38.dp else 60.dp), color, fontSize = 13.sp, fontWeight = FontWeight.Medium)
        Box(Modifier.weight(1f).height(8.dp).clip(Pill).background(Chip)) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(fraction).clip(Pill)
                .background(Brush.horizontalGradient(listOf(color.copy(.58f), color))))
        }
        Text(percent?.let { "${it.roundToInt()}%" } ?: "—", color = color, fontSize = 13.sp, fontFamily = Mono)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HostCard(host: HostStat) {
    CardPanel(if (host.online) null else Rose) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.clip(FieldShape).background(Cyan.copy(.14f)).padding(10.dp)) {
                Symbol(Glyph.Server, Cyan)
            }
            Column(Modifier.weight(1f)) {
                Heading(host.id)
                if (host.baseProbe) Caption(listOfNotNull(if (host.managed) "Managed" else "Probe", host.detail).joinToString(" · "))
            }
            if (host.online) Badge("Online", Mint, pulse = true) else Badge("Offline", Rose)
        }
        if (!host.online) {
            Caption(host.lastSeenMs?.let { "Offline · Last seen ${clockTime(it)}" } ?: "Offline", Amber)
            if (host.metricsAvailable) Caption("Last known readings")
        }
        Gauge("CPU", host.cpuPct.takeIf { host.metricsAvailable }, Cyan, pressure = true)
        Gauge("RAM", host.memPct.takeIf { host.metricsAvailable }, Violet, pressure = true)
        Gauge("Disk", host.diskPct.takeIf { host.metricsAvailable }, Mint, pressure = true)
        if (!host.metricsAvailable) {
            Caption(if (host.online) "Waiting for metrics" else "No recent readings")
            return@CardPanel
        }
        if (host.cpuPct == null) Caption("Waiting for metrics")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (host.memGb != null && host.totalGb != null) {
                Caption(String.format(Locale.US, "RAM %.1f / %.1f GB", host.memGb, host.totalGb), mono = true)
            }
            if (host.load1 != null && host.load5 != null) {
                Caption(String.format(Locale.US, "Load %.2f / %.2f", host.load1, host.load5), mono = true)
            }
        }
        if (host.topCpu.isNotEmpty() || host.topMem.isNotEmpty()) {
            HorizontalDivider(color = Stroke)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                host.topCpu.take(2).forEach { Badge("${it.name} ${it.cpu.roundToInt()}%", Cyan) }
                host.topMem.take(2).forEach { Badge("${it.name} ${it.memMb.roundToInt()} MB", Violet) }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MonitorsTab(
    room: Room, locked: Boolean, offline: Boolean, onAction: (String, String, Int) -> Unit,
    onAdd: (NewMonitor, (String?) -> Unit) -> Unit, onGoToChat: () -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf<String?>(null) }
    var adding by rememberSaveable { mutableStateOf(false) }
    var pausing by rememberSaveable { mutableStateOf<String?>(null) }
    val canChange = !locked && room.monitor && room.live && room.pending == null
    val active = room.services.filterNot { it.paused }
    val healthy = active.count { it.status == "healthy" }
    val pausingService = pausing?.let { key ->
        room.services.firstOrNull { it.monitorKey == key && !it.paused && it.kind != null }
    }
    LaunchedEffect(pausingService) {
        if (pausingService == null) pausing = null
    }
    LaunchedEffect(room.pending != null, offline, room.live) {
        if (room.pending != null || offline || !room.live) {
            adding = false
            pausing = null
        }
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) {
                    Heading("Monitors · ${room.services.size}")
                    Caption(when {
                        room.monitor && !room.agentOnline -> room.agentDetail ?: "Waiting for agent"
                        active.isEmpty() -> "No active checks"
                        else -> "$healthy of ${active.size} healthy"
                    }, if (active.isNotEmpty() && healthy == active.size) Mint else Faint)
                }
                if (room.monitor) Primary("Add", canChange, icon = Glyph.Plus) { adding = true }
            }
        }
        if (room.monitor && !room.live) {
            item { Caption("Prism requires SARVAM_API_KEY on controller", Amber) }
        }
        if (room.services.isEmpty()) {
            item {
                CardPanel {
                    Caption("Add a service, URL, port or host metric, or describe what to watch in Chat.")
                    Choice("Go to Chat", true, onClick = onGoToChat)
                }
            }
        }
        items(room.services, key = { "${it.hostId}:${it.id ?: it.name}" }) { service ->
            val id = service.id
            val key = service.monitorKey
            val changeable = key != null && service.kind != null && room.monitor
            val incident = id != null && id == room.activeMonitorId &&
                (room.incidentHostId == null || service.hostId == room.incidentHostId)
            val isProtected = id != null && id == room.activeMonitorId
            val open = changeable && expanded == key
            val tone = when {
                service.paused || service.status == "unknown" -> Amber
                service.status == "healthy" -> Mint
                else -> Rose
            }
            Column(Modifier.fillMaxWidth().clip(FieldShape).background(Panel)
                .border(1.dp, if (open || tone == Rose) tone.copy(.4f) else Stroke, FieldShape)) {
                Row(
                    Modifier.fillMaxWidth().then(if (changeable) Modifier.clickable { expanded = if (open) null else key } else Modifier)
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Dot(tone)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(service.name, color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        Caption(service.detail.ifBlank { if (service.paused) "Paused" else service.status }, tone)
                        if (service.paused) service.resumeAt?.let { Caption("Resumes at ${clockTime(it)}", Amber) }
                        if (incident) Caption("Active incident", Amber)
                        else if (isProtected) Caption("Active incident on another host", Amber)
                        if (service.kind != null) {
                            Caption(listOfNotNull(service.kind.uppercase(), service.interval?.let { "${it}s" }).joinToString(" · "), mono = true)
                        }
                    }
                    if (changeable) Symbol(if (open) Glyph.Up else Glyph.Down, Faint)
                }
                AnimatedVisibility(open) {
                    Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp)) {
                        service.target?.let { Caption(it, mono = true) }
                        if (room.hosts.size > 1) Caption("Changes to this check apply to all hosts.", Amber)
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            TextButton(enabled = canChange && (!isProtected || service.paused), onClick = {
                                if (service.paused) onAction(checkNotNull(id), "resume", 0) else pausing = key
                            }) { Text(if (service.paused) "Resume" else "Pause", color = if (!canChange || isProtected) Faint else if (service.paused) Mint else Amber) }
                            TextButton(enabled = canChange && !isProtected, onClick = { onAction(checkNotNull(id), "remove", 0) }) {
                                Text("Remove", color = if (!canChange || isProtected) Faint else Rose)
                            }
                        }
                    }
                }
            }
        }
        if (room.hosts.isNotEmpty()) {
            item {
                Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Heading("Fleet", Modifier.weight(1f))
                    Caption("${room.hosts.count { it.online }} / ${room.hosts.size} online", mono = true)
                }
            }
            items(room.hosts, key = { "host-${it.id}" }) { HostCard(it) }
        }
    }
    if (adding) {
        ModalBottomSheet(
            onDismissRequest = { adding = false }, containerColor = Panel,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            AddMonitorForm(canChange, onAdd) { adding = false }
        }
    }
    if (pausing != null && pausingService != null) {
        val serviceId = checkNotNull(pausingService.id)
        val isProtected = serviceId == room.activeMonitorId
        ModalBottomSheet(onDismissRequest = { pausing = null }, containerColor = Panel) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Heading("Pause ${pausingService.name}")
                if (isProtected) Caption("Active incident", Amber)
                else Caption(if (room.hosts.size > 1) "Pause this check on all hosts. Choose a duration to review."
                    else "Choose a duration, then review the approval.")
                listOf("Pause indefinitely" to 0, "Snooze 15m" to 900, "Snooze 1h" to 3600, "Snooze 4h" to 14400).forEach { (label, seconds) ->
                    val allowed = canChange && !isProtected && (seconds == 0 || room.durable?.enabled == true)
                    Row(Modifier.fillMaxWidth().clip(FieldShape).background(Raised).clickable(enabled = allowed) {
                        pausing = null
                        onAction(serviceId, "pause", seconds)
                    }.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Symbol(Glyph.History, if (allowed) Amber else Faint)
                        Text(label, color = if (allowed) Ink else Faint)
                    }
                }
                if (room.durable?.enabled != true) Caption("Timed snoozes require durable workflows.", Amber)
                else if (!room.durable.online) Caption("Sidecar offline. Timers may run late.", Amber)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AddMonitorForm(enabled: Boolean, onAdd: (NewMonitor, (String?) -> Unit) -> Unit, close: () -> Unit) {
    var kind by remember { mutableStateOf("http") }
    var name by remember { mutableStateOf("") }
    val targets = remember { mutableStateMapOf<String, String>() }
    val target = targets[kind].orEmpty()
    var metric by remember { mutableStateOf("cpu_percent") }
    var mount by remember { mutableStateOf("/") }
    var threshold by remember(metric) { mutableFloatStateOf(if (metric == "disk_percent") 90f else 85f) }
    var interval by remember { mutableIntStateOf(30) }
    var failure by remember { mutableStateOf<String?>(null) }
    val metricMode = kind == "metric"
    val destination = if (metricMode) metric else target.trim()
    val trimmedName = name.trim()
    val nameValid = MONITOR_NAME_RE.matches(trimmedName)
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Heading("Add monitor")
        Caption("This check runs on every connected host after Prism approves it.")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("HTTP", "TCP", "Metric", "Systemd").forEach { label ->
                Choice(label, kind == label.lowercase(), enabled) { kind = label.lowercase(); failure = null }
            }
        }
        Caption("Name")
        NightField(name, { if (it.length <= 48) name = it }, "Checkout API", enabled,
            keyboard = KeyboardOptions(imeAction = ImeAction.Next))
        if (name.isNotEmpty() && !nameValid) {
            Caption("Start with a letter or digit; use letters, digits, spaces, or _.:/()%-.", Rose)
        }
        if (metricMode) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("CPU" to "cpu_percent", "RAM" to "memory_percent", "Disk" to "disk_percent").forEach { (label, key) ->
                    Choice(label, metric == key, enabled, when (key) {
                        "cpu_percent" -> Cyan
                        "memory_percent" -> Violet
                        else -> Mint
                    }) { metric = key }
                }
            }
            if (metric == "disk_percent") {
                Caption("Mount")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("/", "/home", "/var", "/tmp").forEach { path ->
                        Choice(path, mount == path, enabled, mono = true) { mount = path }
                    }
                }
            }
            Caption("Threshold   ${threshold.roundToInt()}%", Amber, mono = true)
            Slider(value = threshold, onValueChange = { threshold = it.roundToInt().toFloat() },
                valueRange = 1f..99f, enabled = enabled)
        } else {
            val (label, hint) = when (kind) {
                "http" -> "URL" to "https://example.com/health"
                "tcp" -> "Host and port" to "db.internal:5432"
                else -> "Systemd unit" to "nginx.service"
            }
            Caption(label)
            NightField(target, { if (it.length <= 256) targets[kind] = it }, hint, enabled,
                keyboard = KeyboardOptions(
                    keyboardType = if (kind == "systemd") KeyboardType.Ascii else KeyboardType.Uri,
                    imeAction = ImeAction.Done,
                ))
        }
        Caption("Check every")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(10, 30, 60).forEach { value ->
                Choice("${value}s", interval == value, enabled, mono = true) { interval = value }
            }
        }
        failure?.let { ErrorBanner(it, onDismiss = { failure = null }) }
        Primary("Add monitor", enabled && nameValid && destination.isNotEmpty(), Modifier.fillMaxWidth(), Glyph.Plus) {
            val spec = NewMonitor(trimmedName, kind, destination, interval, threshold.toDouble().takeIf { metricMode },
                mount.takeIf { destination == "disk_percent" && metricMode })
            failure = null
            onAdd(spec) { if (it == null) close() else failure = it }
        }
    }
}
