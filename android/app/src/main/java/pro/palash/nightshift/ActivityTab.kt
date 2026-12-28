package pro.palash.nightshift

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import java.text.SimpleDateFormat
import java.util.Date
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import kotlinx.coroutines.delay
import java.util.Locale

private fun tierColor(tier: String) = when (tier) {
    "safe" -> Mint
    "confirm" -> Amber
    "block" -> Rose
    else -> Cyan
}

@Composable
internal fun ActivityTab(
    room: Room, alerts: Boolean, connected: Boolean, polling: Boolean = false, locked: Boolean,
    toggleAlerts: () -> Unit, fullScreenSettings: (() -> Unit)?, channelWarning: String?,
) {
    var searching by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    val entries = if (query.isBlank()) room.audit else room.audit.filter {
        it.message.contains(query.trim(), ignoreCase = true) || it.tier.contains(query.trim(), ignoreCase = true)
    }
    val locale = Locale.getDefault()
    val dateFormat = remember(locale) { SimpleDateFormat("MMM d", locale) }
    val keyedEntries = remember(entries) {
        val seen = HashMap<String, Int>()
        entries.asReversed().map { entry ->
            val base = "${entry.at}:${entry.tier}:${entry.message.hashCode()}"
            val count = seen.getOrDefault(base, 0)
            seen[base] = count + 1
            "$base:$count" to entry
        }.asReversed()
    }
    val focus = remember { FocusRequester() }
    LazyColumn(
        modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (searching) {
                    OutlinedTextField(query, { query = it }, modifier = Modifier.weight(1f).focusRequester(focus),
                        singleLine = true, placeholder = { Text("Search activity") }, shape = FieldShape)
                    LaunchedEffect(Unit) { focus.requestFocus() }
                } else {
                    Column(Modifier.weight(1f)) {
                        Heading("Activity")
                        Caption("Nightshift ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                    }
                }
                IconButton(onClick = { searching = !searching; query = "" }) {
                    if (searching) Symbol(Glyph.Close, Faint, 21.dp, "Close search")
                    else Symbol(Glyph.Search, Cyan, 21.dp, "Search activity log")
                }
            }
        }
        if (!searching) {
            item {
                Row(
                    Modifier.fillMaxWidth().clip(GroupShape).background(Panel).border(Hairline, GroupShape)
                        .clickable(enabled = !locked, onClick = toggleAlerts).padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Symbol(Glyph.Bell, if (alerts) Mint else Faint)
                    Column(Modifier.weight(1f)) {
                        Heading("Background alerts")
                        when {
                            !alerts -> Caption("Lock-screen alerts are off")
                            polling && connected -> Caption("Polling every 30s for incoming calls", Cyan)
                            polling -> Caption("Polling paused · Retrying in 30s", Amber)
                            connected -> Caption("Connected for incoming calls", Mint)
                            else -> Caption("Reconnecting…", Amber)
                        }
                    }
                    Badge(if (alerts) "Stop" else "Enable", if (alerts) Rose else Cyan)
                }
            }
            if (alerts && channelWarning != null) item { Caption(channelWarning, Amber) }
            if (alerts && fullScreenSettings != null) {
                item {
                    CardPanel(Amber) {
                        Caption("Full-screen calls are off. Android can still show a notification.", Amber)
                        Choice("Open call settings", true, !locked, Amber, onClick = fullScreenSettings)
                    }
                }
            }
            item {
                CardPanel {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Symbol(Glyph.Shield, Cyan)
                        Heading("Safety gate", Modifier.weight(1f))
                        room.policy?.let { Badge(it.replaceFirstChar(Char::uppercase), Lavender) }
                    }
                    val decision = room.decision
                    if (decision == null) {
                        Caption(if (room.live) "Prism enabled · Waiting for a safety check." else "Local rules · Waiting for a safety check.")
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Badge(decision.tier.replaceFirstChar(Char::uppercase), tierColor(decision.tier))
                            Caption(decision.source)
                        }
                        val summary = when (decision.outcome) {
                            "pending" -> "Awaiting approval"
                            "approved" -> if (!room.monitor && room.phase == "recovered") "Approved · Recovery verified" else "Approved"
                            "denied" -> "Request denied"
                            "expired" -> "Approval expired"
                            "cancelled", "canceled" -> "Request cancelled"
                            "blocked" -> "Request blocked"
                            "safe" -> "Allowed"
                            else -> when {
                                room.pending != null -> "Awaiting approval"
                                decision.tier == "block" -> "Request blocked"
                                decision.tier == "safe" -> "Allowed"
                                !room.monitor && room.phase == "recovered" -> "Approved · Recovery verified"
                                else -> "Approval required by policy"
                            }
                        }
                        val targetManaged = room.incidentHostId?.let { id ->
                            room.hosts.firstOrNull { it.id == id }?.managed
                        } ?: room.hosts.any { it.managed }
                        val actionLabel = decision.action
                            ?.takeIf { !(room.monitor && !targetManaged && it == "restart_worker") }
                            ?.replace('_', ' ')
                        Caption(listOfNotNull(summary, actionLabel).joinToString(" · "))
                        if (decision.probabilities.isNotEmpty()) {
                            listOf("safe", "confirm", "block").forEach { tier ->
                                Gauge(
                                    tier.replaceFirstChar(Char::uppercase),
                                    decision.probabilities[tier]?.times(100),
                                    tierColor(tier),
                                )
                            }
                        }
                    }
                }
            }
            if (room.monitor || room.durable != null) item { Workflows(room) }
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Heading(if (searching) "Search results" else "Activity log", Modifier.weight(1f))
                Badge(entries.size.toString(), Lavender)
            }
            if (entries.isEmpty()) Caption(if (query.isBlank()) "No activity yet." else "No matches. Try another phrase.")
        }
        items(keyedEntries.size, key = { keyedEntries[it].first }) { index ->
            val entry = keyedEntries[index].second
            val day = dateFormat.format(Date(entry.at))
            val showDay = index == 0 || day != dateFormat.format(Date(keyedEntries[index - 1].second.at))
            Column(Modifier.fillMaxWidth()) {
                if (showDay) {
                    Caption(day, Lavender, modifier = Modifier.padding(bottom = 10.dp))
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(Modifier.padding(top = 3.dp)) { Dot(tierColor(entry.tier)) }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        SelectionContainer {
                            Text(entry.message, color = Ink, fontSize = 15.sp, lineHeight = 21.sp)
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Caption(clockTime(entry.at), mono = true)
                            Caption(entry.tier.replaceFirstChar(Char::uppercase), tierColor(entry.tier))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Workflows(room: Room) {
    val durable = room.durable
    val tasks = durable?.tasks.orEmpty().filter { it.active }
    CardPanel {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Symbol(Glyph.Pulse, Lavender)
            Heading("Workflows", Modifier.weight(1f))
            when {
                durable?.enabled != true -> Badge("Off", Faint)
                durable.online -> Badge("Online", Mint, pulse = true)
                else -> Badge("Offline", Amber)
            }
        }
        durable?.detective?.let { investigation ->
            WorkflowPanel(Violet) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Detective brief", Modifier.weight(1f), Violet, fontWeight = FontWeight.SemiBold)
                    investigation.at?.let { Caption(clockTime(it), mono = true) }
                }
                val current = investigation.incidentId == room.incidentId
                Badge(if (current) "Current" else "Previous incident", if (current) Mint else Faint)
                Text(investigation.brief, color = Ink, fontSize = 14.sp, lineHeight = 21.sp)
                Caption(listOf(investigation.action.replace('_', ' ').replaceFirstChar(Char::uppercase),
                    investigation.source).filter(String::isNotBlank).joinToString(" · "), Lavender)
                Gauge("Confidence", investigation.confidence?.times(100), Violet)
            }
        }
        if (tasks.isEmpty()) Caption(if (durable?.enabled == true) "No active tasks." else "Durable workflows are disabled.")
        tasks.forEach { task ->
            val (role, tone) = when (task.kind.substringAfterLast('.').lowercase()) {
                "escalation" -> "Escalation" to Rose
                "snooze" -> "Snooze" to Cyan
                "detective" -> "Detective" to Violet
                else -> task.kind.replaceFirstChar(Char::uppercase) to Lavender
            }
            WorkflowPanel(tone) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(role, Modifier.weight(1f), tone, fontWeight = FontWeight.SemiBold)
                    Badge(task.status.replaceFirstChar(Char::uppercase), if (task.status == "sleeping") Amber else tone)
                }
                Caption(task.label, Ink)
                task.wakeAt?.let { Countdown(it) }
            }
        }
    }
}

@Composable
private fun WorkflowPanel(tone: Color, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth().clip(FieldShape).background(tone.copy(.09f))
            .border(1.dp, tone.copy(.25f), FieldShape).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp), content = content,
    )
}

@Composable
private fun Countdown(wakeAt: Long) {
    var now by remember(wakeAt) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(wakeAt) {
        while (now < wakeAt) {
            delay(1000)
            now = System.currentTimeMillis()
        }
    }
    val seconds = ((wakeAt - now + 999) / 1000).coerceAtLeast(0)
    Caption(if (seconds == 0L) "Due now" else String.format(Locale.US,
        "Wakes in %02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60), Amber, mono = true)
}
