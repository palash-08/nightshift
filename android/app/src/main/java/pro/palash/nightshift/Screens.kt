package pro.palash.nightshift

import android.net.Uri
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlin.math.ceil
import kotlin.math.max

internal val Night = Color(0xFF090C13)
internal val Panel = Color(0xFF121722)
internal val Raised = Color(0xFF171C29)
internal val Stroke = Color(0xFF262C3B)
internal val Ink = Color(0xFFEFF1FA)
internal val Faint = Color(0xFF979FB3)
internal val Mint = Color(0xFF5EDDB2)
internal val Amber = Color(0xFFF3C26D)
internal val Rose = Color(0xFFFF828C)
internal val Accent = Color(0xFFB4B5FF)
internal val CardShape = RoundedCornerShape(18.dp)
private val Pill = RoundedCornerShape(12.dp)
private val DockedPhases = setOf("ringing", "paused", "recovered")

private val PhaseName = mapOf(
    "standby" to "On standby",
    "ringing" to "Incoming call",
    "paused" to "Call ended",
    "recovered" to "Service restored",
    "active" to "On call",
    "verifying" to "Verifying recovery",
    "investigating" to "Investigating",
)
private val Scenarios = listOf(
    Triple("nginx_502", "Break Nginx", "502"),
    Triple("cpu_99", "Spike CPU", "99%"),
    Triple("disk_100", "Fill disk", "100%"),
)

@Composable
private fun NightshiftTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Mint,
            onPrimary = Night,
            secondary = Amber,
            background = Night,
            surface = Panel,
            onBackground = Ink,
            onSurface = Ink,
            error = Rose,
        ),
        content = content,
    )
}

@Composable
fun ConnectScreen(
    initialUrl: String,
    busy: Boolean,
    error: String?,
    connect: (String, String) -> Unit,
) {
    NightshiftTheme {
        var url by remember(initialUrl) { mutableStateOf(initialUrl) }
        var password by remember { mutableStateOf("") }
        var localError by remember { mutableStateOf<String?>(null) }
        val shown = localError ?: error
        fun submit() {
            val origin = url.trim().trimEnd('/')
            val problem = originProblem(origin)
            localError = problem
            if (problem == null && !busy) connect(origin, password)
        }
        Column(
            Modifier
                .fillMaxSize()
                .background(Brush.verticalGradient(listOf(Color(0xFF12172A), Night)))
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            BrandRow(mode = "Android")
            Text("Nightshift", color = Ink, fontSize = 30.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = (-1).sp)
            Text(
                "Connect this phone to a private controller. The operator password stays in memory for this session only.",
                color = Faint,
                fontSize = 15.sp,
                lineHeight = 22.sp,
            )
            CardBlock {
                FieldLabel("Controller origin")
                NightField(
                    value = url,
                    onValue = { url = it; localError = null },
                    placeholder = "https://nightshift.example",
                    enabled = !busy,
                    keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                )
                Spacer(Modifier.height(12.dp))
                FieldLabel("Operator password  ·  optional")
                NightField(
                    value = password,
                    onValue = { password = it },
                    placeholder = "Leave blank for the open sandbox",
                    enabled = !busy,
                    password = true,
                    keyboard = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                    onDone = { submit() },
                )
                Text(
                    "HTTPS origin only. HTTP is accepted for localhost, 127.0.0.1 and 10.0.2.2. Enable background alerts after connecting.",
                    color = Faint,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    modifier = Modifier.padding(top = 12.dp),
                )
            }
            if (shown != null) ErrorBanner(shown)
            Button(
                onClick = { submit() },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = Pill,
                colors = ButtonDefaults.buttonColors(containerColor = Mint, contentColor = Night, disabledContainerColor = Raised),
            ) {
                Text(if (busy) "Connecting…" else "Connect", fontWeight = FontWeight.Bold, fontSize = 16.sp)
            }
        }
    }
}

@Composable
fun IncidentScreen(
    room: Room,
    busy: Boolean,
    offline: Boolean,
    error: String?,
    recording: Boolean,
    event: (String, String) -> Unit,
    mic: () -> Unit,
    discard: () -> Unit,
    replay: (String) -> Unit,
    disconnect: () -> Unit,
    alerts: Boolean,
    connected: Boolean,
    toggleAlerts: () -> Unit,
) {
    NightshiftTheme {
        // A typed confirmation must never carry over to another proposal.
        var draft by remember(room.revision, room.pending?.id) { mutableStateOf("") }
        var now by remember { mutableDoubleStateOf(System.currentTimeMillis() / 1000.0) }
        val list = rememberLazyListState()
        val locked = busy || offline || recording
        val pending = room.pending
        val remaining = pending?.let { max(0, ceil(it.expires - now).toInt()) } ?: 0
        val canReplay = room.live && !locked
        LaunchedEffect(pending?.id) {
            while (pending != null) {
                now = System.currentTimeMillis() / 1000.0
                delay(250)
            }
        }
        LaunchedEffect(room.transcript.lastOrNull()?.id, room.phase, pending?.id) {
            if (pending != null || room.phase == "ringing" || room.transcript.isEmpty()) return@LaunchedEffect
            delay(16)
            val last = list.layoutInfo.totalItemsCount - 1
            if (last >= 0) list.animateScrollToItem(last)
        }
        Column(
            Modifier
                .fillMaxSize()
                .background(Night)
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding(),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BrandRow(
                    mode = if (room.monitor) "Live" else "Sandbox",
                    live = room.monitor,
                    modifier = Modifier.weight(1f),
                )
                if (!room.monitor && room.phase != "standby") {
                    TextButton(onClick = { event("reset", "") }, enabled = !locked) {
                        Text("Reset", color = Faint)
                    }
                }
                TextButton(onClick = disconnect, enabled = !busy) { Text("Leave", color = Amber) }
            }
            if (pending != null) {
                Box(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
                    ApprovalCard(
                        pending = pending,
                        remaining = remaining,
                        enabled = !locked && remaining > 0,
                        approve = { event("approve", "") },
                        deny = { event("deny", "") },
                    )
                }
            }
            LazyColumn(
                state = list,
                modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                item { PhaseHero(room, busy) }
                item {
                    OutlinedButton(
                        onClick = toggleAlerts,
                        enabled = !locked,
                        modifier = Modifier.fillMaxWidth(),
                        shape = Pill,
                    ) {
                        Text(when {
                            !alerts -> "Enable background alerts"
                            connected -> "Alerts connected · Stop"
                            else -> "Connecting alerts… · Stop"
                        }, color = if (alerts && connected) Mint else Ink)
                    }
                }
                item { ServiceStrip(room.services) }
                if (room.decision != null || room.audit.isNotEmpty() || room.policy != null) {
                    item(key = "safety") { SafetyPanel(room) }
                }
                if (!room.monitor && room.phase == "standby") {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            SectionLabel("Sandbox incident")
                            Scenarios.forEach { (key, name, value) ->
                                ActionChip(name, value, enabled = !locked) { event("trigger", key) }
                            }
                        }
                    }
                }
                if (room.phase !in DockedPhases && room.phase != "active") {
                    item { PhaseActions(room, locked, event) }
                }
                if (room.transcript.isNotEmpty()) {
                    item { SectionLabel("Transcript") }
                    items(room.transcript, key = { it.id }) { line ->
                        TranscriptLine(
                            line = line,
                            canReplay = canReplay,
                            onReplay = { replay(line.id) },
                        )
                    }
                }
                item { Spacer(Modifier.height(8.dp)) }
            }
            if (room.phase in DockedPhases) {
                Box(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                    PhaseActions(room, locked, event)
                }
            }
            if (error != null) {
                Box(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) { ErrorBanner(error) }
            }
            if (room.phase == "active") {
                Composer(
                    draft = draft,
                    onDraft = { if (it.length <= 400) draft = it },
                    pending = pending != null,
                    recording = recording,
                    busy = busy || offline,
                    live = room.live,
                    repair = room.repair,
                    onSend = {
                        val text = draft.trim()
                        if (text.isNotEmpty() && !locked) {
                            event("say", text)
                            draft = ""
                        }
                    },
                    onQuick = { if (!locked) event("say", it) },
                    mic = mic,
                    discard = discard,
                    hangup = { if (!busy) event("hangup", "") },
                )
            }
        }
    }
}

@Composable
private fun BrandRow(mode: String, live: Boolean = false, modifier: Modifier = Modifier) {
    Row(
        modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(if (live) Mint else Accent))
        Text("NIGHTSHIFT", color = Ink, fontWeight = FontWeight.Bold, letterSpacing = 1.2.sp, fontSize = 12.sp)
        Text(
            mode.uppercase(),
            color = if (live) Mint else Accent,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .clip(RoundedCornerShape(7.dp))
                .background(if (live) Color(0xFF163028) else Color(0xFF202039))
                .padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

@Composable
private fun PhaseHero(room: Room, busy: Boolean) {
    val ringing = room.phase == "ringing"
    val pulse = rememberInfiniteTransition(label = "pulse")
    val glow by pulse.animateFloat(
        0.35f,
        1f,
        infiniteRepeatable(tween(if (ringing) 700 else 1600, easing = LinearEasing), RepeatMode.Reverse),
        label = "glow",
    )
    val tone = when (room.phase) {
        "ringing", "investigating" -> Amber
        "active", "recovered" -> Mint
        "paused", "verifying" -> Accent
        else -> Faint
    }
    val alert = room.services.firstOrNull { it.status == "critical" }?.name ?: room.services.firstOrNull()?.name ?: "Worker"
    val detail = when (room.phase) {
        "standby" -> if (room.monitor) "Waiting for the agent or a healthy worker." else "All systems healthy."
        "ringing" -> "Nightshift · $alert alert"
        "paused" -> "Incident still open"
        "recovered" -> room.transcript.lastOrNull()?.text ?: "Recovery verified."
        "active" -> (room.triage ?: "Live diagnosis") + " · " + if (room.live) "Sarvam voice" else "Text only"
        "verifying" -> "Waiting for three healthy samples"
        "investigating" -> "Diagnosing the worker failure"
        else -> room.phase
    }
    CardBlock {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(
                Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(tone.copy(alpha = 0.16f + 0.18f * glow))
                    .border(1.dp, tone.copy(alpha = glow), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.size(10.dp).clip(CircleShape).background(tone))
            }
            Column(Modifier.weight(1f)) {
                Text(
                    if (busy && room.phase == "standby") "Checking services…" else PhaseName[room.phase] ?: room.phase,
                    color = Ink,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(detail, color = Faint, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun ServiceStrip(services: List<Service>) {
    CardBlock {
        val healthy = services.count { it.status == "healthy" }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            SectionLabel("Service health")
            Spacer(Modifier.weight(1f))
            Text(
                if (services.isEmpty()) "Waiting" else "$healthy/${services.size} healthy",
                color = if (healthy == services.size && services.isNotEmpty()) Mint else Amber,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
            )
        }
        Spacer(Modifier.height(8.dp))
        services.forEach { service ->
            val tone = when (service.status) {
                "healthy" -> Mint
                "unknown" -> Amber
                else -> Rose
            }
            Row(
                Modifier.fillMaxWidth().padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(tone))
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(service.name, color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    Text(
                        if (service.status == "healthy") "Healthy" else service.detail.ifBlank { service.status },
                        color = Faint,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        if (services.isEmpty()) Text("No samples yet", color = Faint, fontSize = 13.sp)
    }
}

@Composable
private fun ApprovalCard(
    pending: Approval,
    remaining: Int,
    enabled: Boolean,
    approve: () -> Unit,
    deny: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(CardShape)
            .background(Color(0xFF2A2416))
            .border(1.dp, Amber.copy(alpha = 0.45f), CardShape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Approval", color = Amber, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            Text("${remaining}s", color = if (remaining <= 10) Rose else Amber, fontFamily = FontFamily.Monospace)
        }
        Text("${pending.label}?", color = Ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
        Text("Expires with this incident. Nothing runs until you approve.", color = Faint, fontSize = 12.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(
                onClick = deny,
                enabled = enabled,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                shape = Pill,
            ) {
                Text("Deny", color = Rose)
            }
            Button(
                onClick = approve,
                enabled = enabled,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                shape = Pill,
                colors = ButtonDefaults.buttonColors(containerColor = Mint, contentColor = Night),
            ) { Text("Approve", fontWeight = FontWeight.Bold) }
        }
    }
}

@Composable
private fun PhaseActions(room: Room, locked: Boolean, event: (String, String) -> Unit) {
    when (room.phase) {
        "ringing" -> Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Button(
                onClick = { event("hangup", "") },
                enabled = !locked,
                modifier = Modifier.weight(1f).height(50.dp),
                shape = Pill,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF3A1C24), contentColor = Rose),
            ) { Text("Decline") }
            Button(
                onClick = { event("answer", "") },
                enabled = !locked,
                modifier = Modifier.weight(1f).height(50.dp),
                shape = Pill,
                colors = ButtonDefaults.buttonColors(containerColor = Mint, contentColor = Night),
            ) { Text("Answer", fontWeight = FontWeight.Bold) }
        }
        "paused" -> Button(
            onClick = { event("resume", "") },
            enabled = !locked,
            modifier = Modifier.fillMaxWidth().height(50.dp),
            shape = Pill,
            colors = ButtonDefaults.buttonColors(containerColor = Amber, contentColor = Night),
        ) { Text("Call back", fontWeight = FontWeight.Bold) }
        "recovered" -> Button(
            onClick = { event("reset", "") },
            enabled = !locked,
            modifier = Modifier.fillMaxWidth().height(50.dp),
            shape = Pill,
            colors = ButtonDefaults.buttonColors(containerColor = Mint, contentColor = Night),
        ) { Text("Done", fontWeight = FontWeight.Bold) }
        "investigating" -> Note("Diagnosing the worker…")
        "verifying" -> Note("Waiting for three healthy samples")
        "standby" -> if (room.monitor) Note("Live monitor is watching the worker.")
        else -> Unit
    }
}

@Composable
private fun TranscriptLine(line: Line, canReplay: Boolean, onReplay: () -> Unit) {
    val mine = line.speaker == "You"
    Column(
        Modifier
            .fillMaxWidth()
            .clip(CardShape)
            .background(if (mine) Raised else Panel)
            .border(1.dp, Stroke, CardShape)
            .padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(line.speaker, color = if (mine) Amber else Mint, fontWeight = FontWeight.Bold, fontSize = 12.sp)
            Spacer(Modifier.weight(1f))
            if (!mine) {
                Text(
                    "Replay",
                    color = Accent,
                    fontSize = 12.sp,
                    modifier = Modifier
                        .alpha(if (canReplay) 1f else 0.4f)
                        .clickable(enabled = canReplay, onClick = onReplay)
                        .padding(4.dp),
                )
            }
        }
        Text(line.text, color = Ink, fontSize = 15.sp, lineHeight = 21.sp, modifier = Modifier.padding(top = 4.dp))
    }
}

@Composable
private fun Composer(
    draft: String,
    onDraft: (String) -> Unit,
    pending: Boolean,
    recording: Boolean,
    busy: Boolean,
    live: Boolean,
    repair: String?,
    onSend: () -> Unit,
    onQuick: (String) -> Unit,
    mic: () -> Unit,
    discard: () -> Unit,
    hangup: () -> Unit,
) {
    if (recording) {
        var seconds by remember { mutableStateOf(CLIP_SECONDS) }
        LaunchedEffect(Unit) {
            while (seconds > 0) {
                delay(1000)
                seconds--
            }
        }
        Column(Modifier.fillMaxWidth().background(Panel).padding(12.dp)) {
            Text("Recording · sends in ${seconds}s", color = Rose, fontWeight = FontWeight.Bold)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = discard) { Text("Discard", color = Ink) }
                Button(onClick = mic, enabled = !busy) { Text("Send voice") }
            }
        }
        return
    }
    val locked = busy
    Column(
        Modifier.fillMaxWidth().background(Panel).border(1.dp, Stroke).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (!pending) {
            Row(
                Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Quick("Check status", enabled = !locked) { onQuick("Check status") }
                if (!repair.isNullOrBlank()) {
                    Quick(repair, enabled = !locked) { onQuick(repair) }
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = mic,
                enabled = !busy && live,
                shape = Pill,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Raised,
                    contentColor = Ink,
                    disabledContainerColor = Raised,
                ),
            ) { Text("Mic") }
            OutlinedTextField(
                value = draft,
                onValueChange = onDraft,
                modifier = Modifier.weight(1f),
                enabled = !locked,
                singleLine = true,
                placeholder = {
                    Text(
                        when {
                            pending -> "Confirm or cancel…"
                            live -> "Ask about the incident…"
                            else -> "Type a reply…"
                        },
                        color = Faint,
                    )
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { onSend() }),
                colors = fieldColors(),
                shape = Pill,
            )
            Button(
                onClick = onSend,
                enabled = !locked && draft.isNotBlank(),
                shape = Pill,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Mint, contentColor = Night),
            ) { Text("Send") }
        }
        TextButton(onClick = hangup, enabled = !busy, modifier = Modifier.align(Alignment.End)) {
            Text("Hang up", color = Rose)
        }
    }
}

@Composable
private fun CardBlock(content: @Composable () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(CardShape)
            .background(Panel)
            .border(1.dp, Stroke, CardShape)
            .padding(12.dp),
    ) { content() }
}

@Composable
private fun NightField(
    value: String,
    onValue: (String) -> Unit,
    placeholder: String,
    enabled: Boolean,
    password: Boolean = false,
    keyboard: KeyboardOptions,
    onDone: (() -> Unit)? = null,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValue,
        modifier = Modifier.fillMaxWidth(),
        enabled = enabled,
        singleLine = true,
        placeholder = { Text(placeholder, color = Faint) },
        visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = keyboard,
        keyboardActions = KeyboardActions(onDone = { onDone?.invoke() }),
        colors = fieldColors(),
        shape = Pill,
    )
}

@Composable
private fun fieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = Accent,
    unfocusedBorderColor = Stroke,
    focusedTextColor = Ink,
    unfocusedTextColor = Ink,
    cursorColor = Mint,
    focusedContainerColor = Raised,
    unfocusedContainerColor = Raised,
    disabledContainerColor = Raised,
)

@Composable
private fun FieldLabel(text: String) {
    Text(text, color = Faint, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(bottom = 6.dp))
}

@Composable
private fun SectionLabel(text: String) {
    Text(text.uppercase(), color = Faint, fontSize = 11.sp, letterSpacing = 1.2.sp, fontWeight = FontWeight.Bold)
}

@Composable
private fun ErrorBanner(text: String) {
    Text(
        text,
        color = Rose,
        fontSize = 13.sp,
        modifier = Modifier
            .fillMaxWidth()
            .clip(Pill)
            .background(Color(0xFF3A1C24))
            .padding(12.dp),
    )
}

@Composable
private fun Note(text: String) {
    Text(text, color = Faint, fontSize = 13.sp, modifier = Modifier.padding(vertical = 4.dp))
}

@Composable
private fun ActionChip(name: String, value: String, enabled: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(Pill)
            .background(Raised)
            .border(1.dp, Stroke, Pill)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(name, color = Ink, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        Text(value, color = Amber, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
    }
}

@Composable
private fun Quick(label: String, enabled: Boolean, onClick: () -> Unit) {
    Text(
        label,
        color = Accent,
        fontSize = 13.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .clip(Pill)
            .background(Raised)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .alpha(if (enabled) 1f else 0.45f),
    )
}

private fun originProblem(raw: String): String? {
    val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return "Enter a controller origin."
    val host = uri.host?.lowercase().orEmpty()
    val scheme = uri.scheme?.lowercase()
    val local = host == "localhost" || host == "127.0.0.1" || host == "10.0.2.2"
    if (host.isEmpty()) return "Enter a controller origin."
    if (scheme != "https" && !(scheme == "http" && local)) return "Use an HTTPS origin."
    if (!uri.userInfo.isNullOrEmpty() || !uri.query.isNullOrEmpty() || !uri.fragment.isNullOrEmpty()) {
        return "Use a bare origin with no credentials, query or path."
    }
    val path = uri.path.orEmpty()
    if (path.isNotEmpty() && path != "/") return "Use a bare origin with no credentials, query or path."
    return null
}
