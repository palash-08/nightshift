package pro.palash.nightshift

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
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
    room: Room, alerts: Boolean, connected: Boolean, locked: Boolean,
    toggleAlerts: () -> Unit, fullScreenSettings: (() -> Unit)?, channelWarning: String?,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Heading("Activity", Modifier.weight(1f))
                Caption("Nightshift ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})", mono = true)
            }
        }
        item {
            Row(
                Modifier.fillMaxWidth().clip(GroupShape).background(Panel).border(Hairline, GroupShape)
                    .clickable(enabled = !locked, onClick = toggleAlerts).padding(16.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Heading("Background alerts")
                    when {
                        !alerts -> Caption("Lock-screen alerts are off")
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
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Heading("Safety Gate", Modifier.weight(1f))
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
                    val summary = when {
                        room.pending != null -> "Awaiting approval"
                        decision.tier == "block" -> "Request blocked"
                        decision.tier == "safe" -> "Allowed"
                        !room.monitor && room.phase == "recovered" -> "Approved · Recovery verified"
                        else -> "Approval required by policy"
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
        item {
            CardPanel {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Heading("Activity log", Modifier.weight(1f))
                    Badge(String.format(Locale.US, "%02d", room.audit.size), Lavender)
                }
                if (room.audit.isEmpty()) Caption("No activity yet")
                room.audit.forEachIndexed { index, entry ->
                    if (index != 0) HorizontalDivider(color = Stroke)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(Modifier.padding(top = 3.dp)) { Dot(tierColor(entry.tier)) }
                        Caption(clockTime(entry.at), mono = true)
                        Text(entry.message, color = Ink, fontSize = 14.sp, lineHeight = 20.sp)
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
            Heading("Durable workflows", Modifier.weight(1f))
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
