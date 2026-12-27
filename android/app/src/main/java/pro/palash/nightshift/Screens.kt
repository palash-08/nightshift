package pro.palash.nightshift

import android.net.Uri
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke as StrokeStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlin.math.ceil
import kotlin.math.max

internal val Night = Color(0xFF0D0D0D)
private val Sheet = Color(0xFF141414)
internal val Panel = Color(0xFF1A1A1A)
internal val Raised = Color(0xFF212121)
private val Control = Color(0xFF242424)
private val Active = Color(0xFF2A2A2A)
internal val Stroke = Color.White.copy(alpha = 0.08f)
internal val Ink = Color(0xFFF5F5F5)
internal val Faint = Color(0xFFACACAC)
internal val Mint = Color(0xFFD6F5CC)
internal val Amber = Color(0xFFFDE68A)
internal val Rose = Color(0xFFFFD6DF)
internal val Accent = Color(0xFFCDEEFF)
private val Blue = Color(0xFF007CF7)
internal val CardShape = RoundedCornerShape(18.dp)
private val Pill = RoundedCornerShape(50)
private val FieldShape = RoundedCornerShape(14.dp)
private val Hairline = BorderStroke(Dp.Hairline, Stroke)
private val Rim = BorderStroke(
    Dp.Hairline,
    Brush.verticalGradient(0f to Color.White.copy(alpha = 0.14f), 0.18f to Stroke, 1f to Stroke),
)

private fun Modifier.cardSurface(color: Color = Panel, border: BorderStroke = Rim) =
    shadow(5.dp, CardShape).clip(CardShape).background(color).border(border, CardShape)

private val WaveHeights = floatArrayOf(1f, 2.4f, 4.5f, 2f, 3.2f, 1.6f, 0.8f)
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
            primary = Blue,
            onPrimary = Color.White,
            secondary = Accent,
            surfaceVariant = Raised,
            onSurfaceVariant = Faint,
            outline = Stroke,
            outlineVariant = Stroke,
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
                .background(Sheet)
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            BrandRow(mode = "Android")
            Spacer(Modifier.height(12.dp))
            Text("Connect to controller", color = Ink, fontSize = 27.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-1).sp)
            Text(
                "Enter your private controller’s origin. The operator password stays in memory for this session only.",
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
                    placeholder = "Leave blank for open sandbox",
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
                colors = primaryColors(),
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
    promptReply: String? = null,
    onMonitorPrompt: (String) -> Unit = {},
    onMonitorAction: (String, String) -> Unit = { _, _ -> },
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
                Modifier.fillMaxWidth().background(Night).padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BrandRow(
                    mode = if (room.monitor) "Live" else "Sandbox",
                    live = room.monitor,
                    modifier = Modifier.weight(1f),
                )
                if (!room.monitor && room.phase != "standby") {
                    TextButton(onClick = { event("reset", "") }, enabled = !locked, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text("Reset", color = if (locked) Faint else Ink)
                    }
                }
                TextButton(onClick = disconnect, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("Leave", color = if (busy) Faint else Rose)
                }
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
                modifier = Modifier.weight(1f).background(Sheet),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item { PhaseHero(room, busy) }
                item {
                    OutlinedButton(
                        onClick = toggleAlerts,
                        enabled = !locked,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        shape = FieldShape,
                        border = Rim,
                        colors = ButtonDefaults.outlinedButtonColors(containerColor = Raised),
                    ) {
                        Text(when {
                            !alerts -> "Enable background alerts"
                            connected -> "Alerts connected · Stop"
                            else -> "Connecting alerts… · Stop"
                        }, color = if (alerts && connected) Mint else Ink)
                    }
                }
                if (room.monitor) {
                    item(key = "monitor_prompt") {
                        MonitorPromptCard(
                            enabled = !locked,
                            reply = promptReply,
                            onSubmit = onMonitorPrompt,
                        )
                    }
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
                item {
                    ServiceStrip(
                        services = room.services,
                        enabled = !locked && room.monitor,
                        onAction = onMonitorAction,
                    )
                }
                if (room.decision != null || room.audit.isNotEmpty() || room.policy != null) {
                    item(key = "safety") { SafetyPanel(room) }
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
    BoxWithConstraints(modifier) {
        val showName = maxWidth >= 204.dp
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Canvas(Modifier.size(28.dp).clip(RoundedCornerShape(24)).background(Ink)) {
                val u = size.width / 28f
                drawCircle(Night, 7.3f * u, Offset(13f * u, 15f * u), style = StrokeStyle(1.8f * u))
                drawCircle(Ink, 6.5f * u, Offset(17f * u, 11f * u))
                drawArc(
                    Night, 70f, 130f, false,
                    Offset(10.5f * u, 4.5f * u), Size(13f * u, 13f * u),
                    style = StrokeStyle(1.8f * u),
                )
                drawLine(Night, Offset(20f * u, 5f * u), Offset(20f * u, 10f * u), 1.6f * u)
                drawLine(Night, Offset(17.5f * u, 7.5f * u), Offset(22.5f * u, 7.5f * u), 1.6f * u)
            }
            if (showName) {
                Text("Nightshift", color = Ink, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.5).sp, fontSize = 17.sp)
            }
            StatusChip(mode, if (live) Mint else Ink)
        }
    }
}

@Composable
private fun StatusChip(text: String, tone: Color) {
    Text(
        text,
        color = tone,
        fontSize = 11.sp,
        fontFamily = FontFamily.Monospace,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .clip(Pill)
            .background(tone.copy(alpha = 0.06f))
            .border(Dp.Hairline, tone.copy(alpha = 0.12f), Pill)
            .padding(horizontal = 9.dp, vertical = 4.dp),
    )
}

@Composable
private fun PulseDial(tone: Color, ringing: Boolean) {
    val pulse = rememberInfiniteTransition(label = "pulse")
    val glow by pulse.animateFloat(
        0.35f, 1f,
        infiniteRepeatable(tween(if (ringing) 700 else 1600, easing = LinearEasing), RepeatMode.Reverse),
        label = "glow",
    )
    Box(
        Modifier.size(68.dp).clip(CircleShape).background(Sheet).border(Hairline, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(
            Modifier.size(54.dp).clip(CircleShape)
                .background(Brush.verticalGradient(listOf(Active, Raised)))
                .border(Rim, CircleShape),
        ) {
            val step = size.width / 10f
            val intensity = 0.7f + glow * 0.3f
            WaveHeights.forEachIndexed { i, height ->
                val x = center.x + (i - 3) * step
                val dy = step * height * intensity / 2f
                drawLine(tone, Offset(x, center.y - dy), Offset(x, center.y + dy), step * 0.5f, StrokeCap.Round)
            }
        }
    }
}

@Composable
private fun PhaseHero(room: Room, busy: Boolean) {
    val ringing = room.phase == "ringing"
    val tone = when (room.phase) {
        "ringing", "investigating", "paused" -> Amber
        "recovered", "verifying" -> Mint
        else -> Accent
    }
    val alert = room.services.firstOrNull { it.status == "critical" }?.name ?: room.services.firstOrNull()?.name ?: "Worker"
    val detail = when (room.phase) {
        "standby" -> when {
            !room.monitor -> "All systems healthy"
            room.services.isEmpty() -> "Waiting for the first sample"
            room.services.size == 1 -> room.services.first().detail.ifBlank { room.services.first().status }
            else -> "${room.services.count { it.status == "healthy" }}/${room.services.size} services healthy"
        }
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
            PulseDial(tone, ringing)
            Column(Modifier.weight(1f)) {
                Text(
                    if (busy && room.phase == "standby") "Checking services…" else PhaseName[room.phase] ?: room.phase,
                    color = Ink,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = (-0.6).sp,
                )
                Text(detail, color = Faint, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun MonitorPromptCard(
    enabled: Boolean,
    reply: String?,
    onSubmit: (String) -> Unit,
) {
    var text by remember { mutableStateOf("") }
    fun submit() {
        val trimmed = text.trim()
        if (trimmed.isNotEmpty() && enabled) {
            onSubmit(trimmed)
            text = ""
        }
    }
    CardBlock {
        SectionLabel("Monitors")
        Spacer(Modifier.height(12.dp))
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.weight(1f)) {
                NightField(
                    value = text,
                    onValue = { if (it.length <= 400) text = it },
                    placeholder = "Watch disk 90%…",
                    enabled = enabled,
                    keyboard = KeyboardOptions(imeAction = ImeAction.Send),
                    onDone = { submit() },
                )
            }
            Button(
                onClick = { submit() },
                enabled = enabled && text.trim().isNotEmpty(),
                shape = Pill,
                colors = primaryColors(),
                modifier = Modifier.heightIn(min = 48.dp),
                contentPadding = PaddingValues(horizontal = 16.dp),
            ) {
                Text("Apply", fontWeight = FontWeight.Bold)
            }
        }
        if (!reply.isNullOrBlank()) {
            Text(
                reply,
                color = Faint,
                fontSize = 12.sp,
                lineHeight = 17.sp,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
    }
}

@Composable
private fun ServiceStrip(
    services: List<Service>,
    enabled: Boolean = false,
    onAction: (String, String) -> Unit = { _, _ -> },
) {
    CardBlock {
        val healthy = services.count { it.status == "healthy" }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            SectionLabel("Service health")
            Spacer(Modifier.weight(1f))
            StatusChip(
                if (services.isEmpty()) "Waiting" else "$healthy/${services.size} healthy",
                when {
                    services.any { it.status == "critical" } -> Rose
                    services.isEmpty() || healthy < services.size -> Amber
                    else -> Mint
                },
            )
        }
        Spacer(Modifier.height(12.dp))
        services.forEachIndexed { index, service ->
            val tone = when {
                service.paused || service.status == "unknown" -> Amber
                service.status == "healthy" -> Mint
                else -> Rose
            }
            if (index > 0) Spacer(Modifier.height(8.dp))
            Column(
                Modifier.fillMaxWidth().clip(FieldShape).background(Raised).border(Hairline, FieldShape)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.size(6.dp).clip(CircleShape).background(tone))
                    Text(service.name, color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    service.kind?.let { StatusChip(it.uppercase(), Faint) }
                }
                Text(
                    if (service.paused) "Paused" else service.detail.ifBlank {
                        if (service.status == "healthy") "Healthy" else service.status
                    },
                    color = tone,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                )
                if (service.id != null) {
                    if (!service.target.isNullOrBlank() && service.target != service.name) {
                        Text(service.target, color = Faint, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            enabled = enabled,
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                            border = Hairline,
                            contentPadding = PaddingValues(horizontal = 8.dp),
                            onClick = { onAction(service.id, if (service.paused) "resume" else "pause") },
                        ) {
                            Text(if (service.paused) "Resume" else "Pause", color = if (enabled) Ink else Faint, fontSize = 13.sp)
                        }
                        TextButton(
                            enabled = enabled,
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                            onClick = { onAction(service.id, "remove") },
                        ) {
                            Text("Remove", color = if (enabled) Rose else Faint, fontSize = 13.sp)
                        }
                    }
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
            .cardSurface(Raised, BorderStroke(Dp.Hairline, Amber.copy(alpha = 0.3f)))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "${pending.label}?",
                color = Ink,
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f).padding(end = 8.dp),
            )
            StatusChip("${remaining}s", if (remaining <= 10) Rose else Amber)
        }
        Text("Nothing runs until you approve. Approval expires with this incident.", color = Faint, fontSize = 12.sp, lineHeight = 16.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(
                onClick = deny,
                enabled = enabled,
                border = Rim,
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
                colors = primaryColors(),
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
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF332529), contentColor = Rose),
            ) { Text("Decline") }
            Button(
                onClick = { event("answer", "") },
                enabled = !locked,
                modifier = Modifier.weight(1f).height(50.dp),
                shape = Pill,
                colors = primaryColors(),
            ) { Text("Answer", fontWeight = FontWeight.Bold) }
        }
        "paused" -> Button(
            onClick = { event("resume", "") },
            enabled = !locked,
            modifier = Modifier.fillMaxWidth().height(50.dp),
            shape = Pill,
            colors = primaryColors(),
        ) { Text("Call back", fontWeight = FontWeight.Bold) }
        "recovered" -> Button(
            onClick = { event("reset", "") },
            enabled = !locked,
            modifier = Modifier.fillMaxWidth().height(50.dp),
            shape = Pill,
            colors = primaryColors(),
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
            .cardSurface(if (mine) Raised else Panel)
            .padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(line.speaker, color = if (mine) Faint else Accent, fontWeight = FontWeight.Bold, fontSize = 12.sp)
            Spacer(Modifier.weight(1f))
            if (!mine) {
                TextButton(
                    onClick = onReplay,
                    enabled = canReplay,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text("Replay", color = if (canReplay) Accent else Faint, fontSize = 13.sp)
                }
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
            Text("Recording · sends in ${seconds}s", color = Rose, fontFamily = FontFamily.Monospace)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = discard, modifier = Modifier.heightIn(min = 48.dp)) { Text("Discard", color = Ink) }
                Button(onClick = mic, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { Text("Send voice") }
            }
        }
        return
    }
    val locked = busy
    Column(
        Modifier.fillMaxWidth().cardSurface().padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!pending) {
                    Quick("Check status", enabled = !locked) { onQuick("Check status") }
                    if (!repair.isNullOrBlank()) {
                        Quick(repair, enabled = !locked) { onQuick(repair) }
                    }
                }
            }
            TextButton(onClick = hangup, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Hang up", color = if (busy) Faint else Rose)
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = mic,
                enabled = !busy && live,
                modifier = Modifier.heightIn(min = 48.dp),
                shape = FieldShape,
                border = Rim,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Control,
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
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { onSend() }),
                colors = fieldColors(),
                shape = FieldShape,
            )
            Button(
                onClick = onSend,
                enabled = !locked && draft.isNotBlank(),
                modifier = Modifier.heightIn(min = 48.dp),
                shape = FieldShape,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                colors = primaryColors(),
            ) { Text("Send") }
        }
    }
}

@Composable
private fun CardBlock(content: @Composable () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .cardSurface()
            .padding(16.dp),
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
        placeholder = { Text(placeholder, color = Faint, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = keyboard,
        keyboardActions = KeyboardActions(onDone = { onDone?.invoke() }),
        colors = fieldColors(),
        shape = FieldShape,
    )
}

@Composable
private fun primaryColors() = ButtonDefaults.buttonColors(
    containerColor = Blue,
    contentColor = Color.White,
    disabledContainerColor = Active,
    disabledContentColor = Faint,
)

@Composable
private fun fieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = Blue,
    unfocusedBorderColor = Stroke,
    focusedTextColor = Ink,
    unfocusedTextColor = Ink,
    cursorColor = Blue,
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
    Text(text, color = Ink, fontSize = 15.sp, letterSpacing = (-0.3).sp, fontWeight = FontWeight.SemiBold)
}

@Composable
private fun ErrorBanner(text: String) {
    Text(
        text,
        color = Rose,
        fontSize = 13.sp,
        modifier = Modifier
            .fillMaxWidth()
            .clip(FieldShape)
            .background(Color(0xFF332529))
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
            .clip(FieldShape)
            .background(Raised)
            .border(Rim, FieldShape)
            .clickable(enabled = enabled, onClick = onClick)
            .heightIn(min = 52.dp)
            .alpha(if (enabled) 1f else 0.5f)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(name, color = Ink, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        StatusChip(value, Accent)
    }
}

@Composable
private fun Quick(label: String, enabled: Boolean, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.heightIn(min = 48.dp),
        border = Hairline,
        colors = ButtonDefaults.outlinedButtonColors(containerColor = Raised, contentColor = Accent),
        contentPadding = PaddingValues(horizontal = 12.dp),
    ) {
        Text(label, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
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
