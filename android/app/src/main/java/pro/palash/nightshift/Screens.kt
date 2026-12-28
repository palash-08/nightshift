package pro.palash.nightshift

import android.net.Uri
import androidx.compose.foundation.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import kotlinx.coroutines.delay
import kotlin.math.ceil
import kotlin.math.max

private enum class AppTab(val label: String, val icon: Glyph) {
    Chat("Chat", Glyph.Chat),
    Monitors("Monitors", Glyph.Pulse),
    Activity("Activity", Glyph.History),
}

private val Scenarios = listOf(
    Triple("nginx_502", "Break Nginx", "502"),
    Triple("cpu_99", "Spike CPU", "99%"),
    Triple("disk_100", "Fill disk", "100%"),
)

private val LiveSuggestions = listOf(
    "What's using CPU right now?",
    "Watch disk 90%",
    "Watch nginx",
)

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
                .midnight(hero = true)
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 28.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                BrandMark(size = 68.dp)
                Spacer(Modifier.weight(1f))
                Badge("v${BuildConfig.VERSION_NAME}", Lavender)
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Nightshift", style = TextStyle(brush = Brush.horizontalGradient(listOf(Ink, Lavender, Cyan)),
                    fontSize = 38.sp, fontWeight = FontWeight.Bold, letterSpacing = (-1.6).sp))
                Text("Connect to your controller to monitor services and handle alerts by voice.",
                    color = Faint, fontSize = 16.sp, lineHeight = 24.sp)
            }
            CardPanel {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Controller URL", color = Faint, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    NightField(
                        value = url,
                        onValue = { url = it; localError = null },
                        placeholder = "https://host.ts.net:8443",
                        enabled = !busy,
                        keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Password (optional)", color = Faint, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    NightField(
                        value = password,
                        onValue = { password = it },
                        placeholder = "Leave blank for sandbox",
                        enabled = !busy,
                        password = true,
                        keyboard = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                        onDone = { submit() },
                    )
                }
            }
            if (shown != null) ErrorBanner(shown)
            Primary(if (busy) "Connecting…" else "Connect", !busy, Modifier.fillMaxWidth()) { submit() }
            Text(
                "Password stays in memory only. HTTPS required except localhost.",
                color = Faint.copy(alpha = 0.75f),
                fontSize = 12.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun IncidentScreen(
    room: Room,
    busy: Boolean,
    offline: Boolean,
    error: String?,
    recording: Boolean,
    event: (String, String) -> Unit,
    mic: () -> Unit,
    sendClip: () -> Unit,
    discard: () -> Unit,
    replay: (String) -> Unit,
    disconnect: () -> Unit,
    alerts: Boolean,
    connected: Boolean,
    toggleAlerts: () -> Unit,
    fullScreenSettings: (() -> Unit)?,
    channelWarning: String?,
    handsFree: Boolean,
    voiceStatus: String,
    audioLine: String?,
    preparing: Boolean,
    clipReady: Boolean,
    position: () -> Pair<Int, Int>?,
    transcribing: Boolean,
    openPermissions: (() -> Unit)?,
    muted: Boolean,
    toggleHandsFree: () -> Unit,
    toggleMute: () -> Unit,
    stopSpeaking: () -> Unit,
    onRinging: () -> Unit,
    resumed: Boolean,
    onMonitorPrompt: (String, (Boolean) -> Unit) -> Unit,
    onMonitorAction: (String, String, Int) -> Unit,
    onSay: (String, (Boolean) -> Unit) -> Unit,
    onBriefing: (String) -> Unit,
    onAdd: (NewMonitor, (String?) -> Unit) -> Unit,
    onDismissError: (() -> Unit)? = null,
) {
    NightshiftTheme {
        var tab by rememberSaveable { mutableStateOf(AppTab.Chat) }
        val focus = LocalFocusManager.current
        var draft by rememberSaveable(room.serverEpoch, room.incidentId, room.phase, room.pending?.id) { mutableStateOf("") }
        var previousPendingId by rememberSaveable { mutableStateOf<String?>(null) }
        var approvalChanged by rememberSaveable { mutableStateOf(false) }
        val pending = room.pending
        var now by remember(pending?.id) { mutableDoubleStateOf(System.currentTimeMillis() / 1000.0) }
        var elapsed by remember(recording) { mutableStateOf(0) }
        val list = rememberLazyListState()
        val locked = busy || offline || recording
        val remaining = pending?.let { max(0, ceil(it.expires - now).toInt()) } ?: 0
        val canReplay = room.live && !locked
        val hasAlert = room.phase == "ringing"

        LaunchedEffect(recording) {
            while (recording && elapsed < CLIP_SECONDS) {
                delay(1000)
                elapsed += 1
            }
        }
        LaunchedEffect(pending?.id) {
            val prev = previousPendingId
            val next = pending?.id
            if (prev != null && next != null && prev != next) {
                approvalChanged = true
            } else if (next == null) {
                approvalChanged = false
            }
            previousPendingId = next
            while (pending != null) {
                now = System.currentTimeMillis() / 1000.0
                delay(250)
            }
        }
        val keyboard = WindowInsets.isImeVisible
        LaunchedEffect(room.transcript.lastOrNull()?.id, tab, keyboard) {
            if (tab == AppTab.Chat && room.transcript.isNotEmpty()) {
                delay(24)
                list.animateScrollToItem(room.transcript.lastIndex)
            }
        }
        LaunchedEffect(hasAlert, room.incidentId, room.reminder?.id) {
            if (hasAlert) {
                focus.clearFocus()
                tab = AppTab.Chat
            }
        }

        var language by rememberSaveable { mutableStateOf(room.briefing?.lang ?: "en-IN") }
        val critical = room.services.any { !it.paused && it.status == "critical" }
        val health = when {
            offline || critical -> Rose
            room.monitor && (!room.agentOnline || !room.anyHostOnline) || room.hosts.any { !it.online } -> Amber
            room.services.isNotEmpty() && room.services.all { it.paused || it.status == "unknown" } -> Amber
            else -> Mint
        }
        LaunchedEffect(hasAlert, room.incidentId, room.reminder?.id, tab, resumed) {
            if (hasAlert && tab == AppTab.Chat && resumed) {
                withFrameNanos { }
                onRinging()
            }
        }
        Column(
            Modifier.fillMaxSize().midnight().statusBarsPadding().navigationBarsPadding().imePadding(),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 6.dp, top = if (keyboard) 0.dp else 6.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                BrandMark(34.dp)
                Column(Modifier.weight(1f).padding(start = 4.dp), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text("Nightshift", color = Ink, fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        Dot(health, pulse = health == Mint)
                        Text(
                            when {
                                offline -> "Offline"
                                !room.monitor -> "Sandbox"
                                !room.anyHostOnline -> "No hosts online"
                                else -> "Live"
                            },
                            color = if (offline) Rose else if (room.monitor) health else Lavender,
                            fontSize = 11.sp, fontWeight = FontWeight.Medium,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (!room.monitor && room.phase != "standby") {
                    TextButton(enabled = !locked, onClick = { event("reset", "") }, contentPadding = PaddingValues(4.dp)) {
                        Text("Reset", color = Faint)
                    }
                }
                IconButton(onClick = toggleMute) {
                    Symbol(if (muted) Glyph.Muted else Glyph.Audio, if (muted) Amber else Cyan, 23.dp,
                        if (muted) "Muted · Unmute replies" else "Mute spoken replies")
                }
                val alertTone = if (!alerts) Lavender else if (connected) Mint else Amber
                Box(Modifier.heightIn(min = 48.dp).clip(Pill).clickable(!locked, onClick = toggleAlerts),
                    contentAlignment = Alignment.Center) {
                    Badge(if (!alerts) "Alerts off" else if (connected) "Alerts on" else "Connecting…", alertTone)
                }
                IconButton(onClick = disconnect, enabled = !busy) {
                    Symbol(Glyph.Exit, Faint, description = "Leave controller")
                }
            }
            if (!keyboard || tab != AppTab.Chat) {
                SegmentedTabs(tab, critical, pending != null || room.durable?.tasks?.any { it.active } == true) { tab = it }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp), color = Cyan, trackColor = Raised)
            if (tab != AppTab.Chat && room.phase != "standby") {
                StickyCallStrip(room, locked, event) { tab = AppTab.Chat }
            }
            // Main content
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when (tab) {
                    AppTab.Chat -> {
                        ChatTab(
                            room = room,
                            list = list,
                            locked = locked,
                            canReplay = canReplay,
                            audioLine = audioLine,
                            event = event,
                            replay = replay,
                            language = language,
                            selectLanguage = { language = it },
                            onBriefing = onBriefing,
                            onSuggestion = { suggestion ->
                                if (room.monitor) onMonitorPrompt(suggestion) {}
                                else event("trigger", suggestion)
                            },
                        )
                    }
                    AppTab.Monitors -> {
                        MonitorsTab(
                            room = room,
                            locked = locked,
                            offline = offline,
                            onAction = onMonitorAction,
                            onAdd = onAdd,
                            onGoToChat = { tab = AppTab.Chat },
                        )
                    }
                    AppTab.Activity -> {
                        ActivityTab(
                            room = room,
                            alerts = alerts,
                            connected = connected,
                            locked = locked,
                            toggleAlerts = toggleAlerts,
                            fullScreenSettings = fullScreenSettings,
                            channelWarning = channelWarning,
                        )
                    }
                }
            }

            // Errors, approvals and recording controls persist across all tabs.
            if (error != null) {
                Box(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                    ErrorBanner(error, onDismiss = if (offline) null else onDismissError)
                }
            }

            if (openPermissions != null && !offline) {
                TextButton(onClick = openPermissions, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                    Text("Open microphone settings", color = Cyan)
                }
            }
            if (pending != null) {
                ApprovalBar(
                    pending = pending,
                    remaining = remaining,
                    enabled = !locked && remaining > 0,
                    changed = approvalChanged,
                    approve = { event("approve", "") },
                    deny = { event("deny", "") },
                )
            }

            if (audioLine != null) key(audioLine) { PlaybackBar(preparing, position, stopSpeaking) }
            if (transcribing) {
                Caption("Transcribing voice message…", Cyan, modifier = Modifier.padding(horizontal = 18.dp))
            }
            if (!recording && room.supportsVoice && (handsFree || (tab == AppTab.Chat && !keyboard))) {
                VoiceControls(handsFree, voiceStatus, muted, locked) {
                    focus.clearFocus()
                    toggleHandsFree()
                }
            }
            if (recording) {
                RecordingBar(elapsed, clipReady, sendClip, discard)
            } else if (tab == AppTab.Chat && room.canChat) {
                UnifiedComposer(
                    room = room,
                    draft = draft,
                    onDraft = { if (it.length <= 400) draft = it },
                    locked = locked,
                    mic = {
                        focus.clearFocus()
                        mic()
                    },
                    onSend = {
                        val text = draft.trim()
                        if (text.isNotEmpty() && !locked) {
                            if (room.phase == "active") {
                                onSay(text) { ok -> if (ok && draft.trim() == text) draft = "" }
                            } else if (room.monitor) {
                                onMonitorPrompt(text) { ok -> if (ok && draft.trim() == text) draft = "" }
                            }
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun SegmentedTabs(current: AppTab, critical: Boolean, activity: Boolean, onSelect: (AppTab) -> Unit) {
    Row(
        Modifier.padding(horizontal = 14.dp, vertical = 6.dp).fillMaxWidth()
            .clip(Pill).background(Night.copy(.64f)).border(Hairline, Pill).padding(4.dp),
    ) {
        AppTab.entries.forEach { tab ->
            val active = current == tab
            val dot = when (tab) {
                AppTab.Monitors -> Rose.takeIf { critical }
                AppTab.Activity -> Amber.takeIf { activity }
                else -> null
            }
            Row(
                Modifier.weight(if (tab == AppTab.Chat) .84f else 1.08f).clip(Pill)
                    .background(if (active) Brush.linearGradient(listOf(Indigo.copy(.58f), Cyan.copy(.22f))) else SolidColor(Color.Transparent))
                    .border(1.dp, if (active) Periwinkle.copy(.64f) else Color.Transparent, Pill)
                    .semantics { selected = active }.clickable(role = Role.Tab) { onSelect(tab) }
                    .heightIn(min = 48.dp).padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
            ) {
                if (active) Symbol(tab.icon, Cyan, 17.dp)
                Text(tab.label, color = if (active) Ink else Faint, fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false))
                if (dot != null) Box(Modifier.size(6.dp).clip(CircleShape).background(dot))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChatTab(
    room: Room, list: LazyListState, locked: Boolean, canReplay: Boolean, audioLine: String?,
    event: (String, String) -> Unit, replay: (String) -> Unit,
    language: String, selectLanguage: (String) -> Unit, onBriefing: (String) -> Unit,
    onSuggestion: (String) -> Unit,
) {
    if (room.phase == "ringing") {
        IncomingCallView(room, locked, event)
        return
    }
    Column(Modifier.fillMaxSize()) {
        PhaseBanner(room, locked, event)
        val standby = room.phase == "standby"
        val empty = room.transcript.isEmpty()
        if (room.monitor && standby && !empty && room.pending == null && !WindowInsets.isImeVisible) {
            BriefingControls(language, selectLanguage, !locked, onBriefing)
        }
        if (empty) {
            Column(
                Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                CallOrb()
                val title = when {
                    !standby -> "Nightshift"
                    !room.monitor -> "Sandbox ready"
                    room.services.any { !it.paused && it.status == "critical" } -> "Check your monitors"
                    !room.agentOnline -> "Waiting for agent"
                    else -> "On standby"
                }
                Text(title, color = Ink, fontSize = 26.sp, letterSpacing = (-.8).sp, fontWeight = FontWeight.SemiBold)
                Text(if (room.monitor) "Ask about your fleet or tell me what to watch."
                    else "Choose a sandbox incident to start a call.",
                    color = Faint, fontSize = 15.sp, lineHeight = 22.sp, textAlign = TextAlign.Center)
                if (room.monitor && standby) {
                    BriefingControls(language, selectLanguage, !locked && room.pending == null, onBriefing)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (room.monitor && standby) {
                        LiveSuggestions.forEach { text ->
                            Choice(text, false, !locked) { onSuggestion(text) }
                        }
                    } else if (standby) {
                        Scenarios.forEach { (key, label, code) ->
                            Choice("$label · $code", true, !locked, tone = when (key) {
                                "nginx_502" -> Rose
                                "cpu_99" -> Cyan
                                else -> Amber
                            }) { onSuggestion(key) }
                        }
                    }
                }
            }
        } else {
            LazyColumn(
                state = list, modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                items(room.transcript, key = { it.id }) { line ->
                    ChatMessageRow(line, canReplay, audioLine == line.id) { replay(line.id) }
                }
            }
        }
        if (room.phase == "active" && room.pending == null && !WindowInsets.isImeVisible) {
            val quickReplies = listOfNotNull("Check status", room.repair?.takeIf { it.isNotBlank() }).distinct()
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                quickReplies.forEach { reply ->
                    Choice(reply, false, !locked, Cyan) { event("say", reply) }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BriefingControls(language: String, select: (String) -> Unit, enabled: Boolean, play: (String) -> Unit) {
    FlowRow(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Primary("Briefing", enabled, icon = Glyph.Sun) { play(language) }
        Choice("English", language == "en-IN", enabled) { select("en-IN") }
        Choice("Hinglish", language == "hinglish", enabled) { select("hinglish") }
    }
}

@Composable
private fun IncomingCallView(room: Room, locked: Boolean, event: (String, String) -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        CallOrb(incoming = true, diameter = 192.dp)
        Badge("Incoming alert", Rose, pulse = true)
        Text(room.alertTitle, color = Ink, fontSize = 28.sp, fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center, letterSpacing = (-.7).sp)
        room.failingService?.detail?.takeIf { it.isNotBlank() }?.let { Caption(it, mono = true) }
        room.reminder?.let { Badge(it.message.ifBlank { "Missed call reminder" }, Amber, maxLines = 2) }
        Spacer(Modifier.height(6.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = { event("hangup", "") }, enabled = !locked,
                modifier = Modifier.weight(1f).heightIn(min = 56.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Rose.copy(.18f), contentColor = Rose)) {
                Text("Decline", fontWeight = FontWeight.SemiBold)
            }
            Button(onClick = { event("answer", "") }, enabled = !locked,
                modifier = Modifier.weight(1f).heightIn(min = 56.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Mint, contentColor = Night)) {
                Text("Answer", fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun StickyCallStrip(
    room: Room,
    locked: Boolean,
    event: (String, String) -> Unit,
    onViewCall: () -> Unit,
) {
    val ringing = room.phase == "ringing"
    val (label, tone) = when (room.phase) {
        "ringing" -> "Incoming · ${room.alertTitle}" to Rose
        "active" -> "On call · ${room.alertTitle}" to Mint
        "investigating" -> "Diagnosing · ${room.alertTitle}" to Amber
        "verifying" -> "Verifying · ${room.monitorSuccesses.coerceIn(0, 3)}/3" to Mint
        "paused" -> "Call paused · ${room.alertTitle}" to Amber
        "recovered" -> "Recovered · ${room.alertTitle}" to Mint
        else -> return
    }
    Row(
        Modifier.fillMaxWidth().background(tone.copy(.1f))
            .border(1.dp, tone.copy(.28f))
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Dot(tone, pulse = ringing || room.phase == "active")
        Text(
            label, color = tone, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
        )
        if (ringing) {
            TextButton(
                onClick = { event("hangup", "") }, enabled = !locked,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                modifier = Modifier.background(Rose.copy(.16f), Pill),
            ) {
                Text("Cancel", color = if (locked) Faint else Rose, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
            TextButton(
                onClick = { event("answer", "") }, enabled = !locked,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                modifier = Modifier.background(if (locked) Chip else Mint, Pill),
            ) {
                Text("Answer", color = if (locked) Faint else Night, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
        } else {
            TextButton(
                onClick = onViewCall,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                modifier = Modifier.background(tone.copy(.16f), Pill),
            ) {
                Text("View call", color = tone, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun PhaseBanner(room: Room, locked: Boolean, event: (String, String) -> Unit) {
    val (label, tone) = when (room.phase) {
        "active" -> "On call · ${room.alertTitle}" to Mint
        "investigating" -> "Diagnosing failure…" to Amber
        "verifying" -> "Verifying recovery · ${room.monitorSuccesses.coerceIn(0, 3)}/3" to Mint
        "paused" -> "Call ended · incident still open" to Amber
        "recovered" -> "Service restored" to Mint
        else -> return
    }
    Row(
        Modifier
            .fillMaxWidth()
            .background(tone.copy(alpha = 0.08f))
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (room.phase == "active") CallOrb(diameter = 38.dp) else Dot(tone)
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, color = tone, fontSize = 13.sp, fontWeight = FontWeight.Medium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!room.triage.isNullOrBlank() && room.phase in setOf("active", "investigating", "verifying", "paused")) {
                Text(room.triage, color = Faint, fontSize = 12.sp, lineHeight = 16.sp,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        if (room.phase == "active") {
            TextButton(onClick = { event("hangup", "") }, enabled = !locked) {
                Text("End call", color = if (locked) Faint else Rose)
            }
        } else if (room.phase == "paused") {
            Text(
                "Call back",
                color = Periwinkle,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .clip(Pill)
                    .clickable(enabled = !locked) { event("resume", "") }
                    .padding(horizontal = 8.dp, vertical = 16.dp),
            )
        } else if (room.phase == "recovered") {
            Text(
                "Done",
                color = Mint,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .clip(Pill)
                    .clickable(enabled = !locked) { event("reset", "") }
                    .padding(horizontal = 8.dp, vertical = 16.dp),
            )
        }
    }
}

@Composable
private fun ChatMessageRow(line: Line, canReplay: Boolean, playing: Boolean, onReplay: () -> Unit) {
    if (line.speaker == "You") {
        Box(Modifier.fillMaxWidth().padding(start = 42.dp), contentAlignment = Alignment.CenterEnd) {
            Text(line.text, color = Color.White, fontSize = 15.sp, lineHeight = 22.sp,
                modifier = Modifier.clip(RoundedCornerShape(20.dp, 20.dp, 6.dp, 20.dp))
                    .background(Action).padding(horizontal = 16.dp, vertical = 12.dp))
        }
    } else {
        val shape = RoundedCornerShape(20.dp, 20.dp, 20.dp, 6.dp)
        Column(Modifier.padding(end = 24.dp).clip(shape).background(Panel)
            .background(Brush.linearGradient(listOf(Indigo.copy(.14f), Cyan.copy(.04f))))
            .border(1.dp, Periwinkle.copy(.28f), shape).padding(start = 16.dp, end = 12.dp, bottom = 14.dp)) {
            Row(Modifier.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                BrandMark(24.dp)
                Text(line.speaker, Modifier.weight(1f), color = Lavender, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                if ((canReplay || playing) && line.speaker == "Nightshift") {
                    val tone = if (playing) Rose else Cyan
                    TextButton(onClick = onReplay, contentPadding = PaddingValues(horizontal = 10.dp)) {
                        Symbol(if (playing) Glyph.Stop else Glyph.Audio, tone, 17.dp)
                        Spacer(Modifier.width(6.dp))
                        Text(if (playing) "Stop" else "Listen", color = tone, fontSize = 13.sp)
                    }
                }
            }
            SelectionContainer {
                Text(line.text, color = Ink, fontSize = 15.sp, lineHeight = 22.sp)
            }
        }
    }
}

@Composable
private fun ApprovalBar(
    pending: Approval,
    remaining: Int,
    enabled: Boolean,
    changed: Boolean,
    approve: () -> Unit,
    deny: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .background(Night)
            .background(Amber.copy(.1f)).border(1.dp, Amber.copy(.35f))
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (changed) {
            Caption("Approval changed — review the new request before replying.", Amber)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "${pending.label}?",
                color = Ink,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            Text(
                "${remaining}s",
                color = if (remaining <= 10) Rose else Amber,
                fontSize = 12.sp,
                fontFamily = Mono,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(
                onClick = deny,
                enabled = enabled,
                border = Hairline,
                shape = Pill,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
            ) {
                Text("Cancel", color = Ink, fontSize = 14.sp)
            }
            Button(
                onClick = approve,
                enabled = enabled,
                shape = Pill,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Amber, contentColor = Night),
            ) {
                Text("Approve", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            }
        }
    }
}

@Composable
private fun RecordingBar(elapsed: Int, ready: Boolean, sendClip: () -> Unit, discard: () -> Unit) {
    Row(
        Modifier.padding(10.dp).fillMaxWidth().clip(GroupShape).background(Panel).background(Rose.copy(.13f))
            .border(1.dp, Rose.copy(.45f), GroupShape).padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Dot(if (ready) Mint else Rose, pulse = !ready)
        Column(Modifier.weight(1f)) {
            Text(if (ready) "Clip ready" else "Recording", color = if (ready) Mint else Rose, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Caption(if (ready) "${CLIP_SECONDS}s" else "${max(0, CLIP_SECONDS - elapsed)}s left", Ink, mono = true)
        }
        TextButton(onClick = discard) { Text("Discard", color = Ink) }
        Primary("Send", true, onClick = sendClip)
    }
}

@Composable
private fun PlaybackBar(preparing: Boolean, position: () -> Pair<Int, Int>?, stop: () -> Unit) {
    var timing by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    LaunchedEffect(preparing) {
        while (!preparing) {
            timing = position()
            delay(300)
        }
    }
    fun time(ms: Int) = "${ms / 60000}:${(ms / 1000 % 60).toString().padStart(2, '0')}"
    Row(
        Modifier.padding(horizontal = 12.dp, vertical = 4.dp).fillMaxWidth()
            .clip(FieldShape).background(Raised).border(1.dp, Periwinkle.copy(.4f), FieldShape)
            .padding(start = 14.dp, end = 5.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (preparing) CircularProgressIndicator(Modifier.size(20.dp), color = Cyan, strokeWidth = 2.dp)
        else SpeakingWave()
        Column(Modifier.weight(1f)) {
            Text(if (preparing) "Loading audio…" else "Speaking", color = Ink,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            timing?.takeIf { it.second > 0 }?.let { (elapsed, total) ->
                Caption("${time(elapsed)} / ${time(total)}", mono = true)
            }
        }
        TextButton(onClick = stop, colors = ButtonDefaults.textButtonColors(contentColor = Rose)) {
            Symbol(Glyph.Stop, Rose, 18.dp)
            Spacer(Modifier.width(6.dp))
            Text("Stop", fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun VoiceControls(
    enabled: Boolean, status: String, muted: Boolean, locked: Boolean, toggle: () -> Unit,
) {
    val tone = if (enabled) Mint else Lavender
    Row(
        Modifier.padding(horizontal = 12.dp).fillMaxWidth().clip(Pill)
            .toggleable(enabled, enabled = enabled || !locked, role = Role.Switch, onValueChange = { toggle() })
            .heightIn(min = 48.dp).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (enabled) Dot(tone, pulse = true) else Symbol(Glyph.Pulse, tone, 18.dp)
        Text("Hands-free", color = tone, fontSize = 14.sp, fontWeight = FontWeight.Medium)
        Text(if (muted) "Replies muted" else if (enabled) status else "",
            color = if (muted) Amber else Faint, modifier = Modifier.weight(1f),
            fontSize = 12.sp, textAlign = TextAlign.End)
        Switch(checked = enabled, onCheckedChange = null, enabled = enabled || !locked)
    }
}

@Composable
private fun UnifiedComposer(
    room: Room, draft: String, onDraft: (String) -> Unit, locked: Boolean,
    mic: () -> Unit, onSend: () -> Unit,
) {
    val canSend = !locked && draft.isNotBlank()
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
        if (draft.length >= 360) Caption("${draft.length} / 400 characters", Amber, mono = true)
        if (!room.live) Caption("Voice is off on this controller. You can still type.", Amber,
            modifier = Modifier.padding(start = 6.dp, bottom = 6.dp))
        Row(
            Modifier.fillMaxWidth().clip(GroupShape).background(Panel)
                .border(1.dp, if (locked) Stroke else Periwinkle.copy(.48f), GroupShape)
                .padding(horizontal = 6.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            IconButton(onClick = mic, enabled = room.supportsVoice && !locked,
                modifier = Modifier.size(48.dp).background(if (room.supportsVoice && !locked) Cyan else Chip, CircleShape)) {
                Symbol(Glyph.Mic, if (room.supportsVoice && !locked) Night else Faint, 24.dp,
                    if (room.supportsVoice) "Record voice message" else "Voice unavailable")
            }
            BasicTextField(
                value = draft, onValueChange = onDraft, enabled = !locked,
                maxLines = 3, textStyle = TextStyle(color = Ink, fontSize = 15.sp, lineHeight = 21.sp),
                cursorBrush = SolidColor(Cyan),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { if (canSend) onSend() }),
                modifier = Modifier.weight(1f).semantics { contentDescription = "Message Nightshift" },
                decorationBox = { input ->
                    Box(Modifier.fillMaxWidth().heightIn(min = 48.dp), contentAlignment = Alignment.CenterStart) {
                        if (draft.isEmpty()) Text(when {
                            room.pending != null -> "Confirm or cancel…"
                            room.phase == "active" -> "Ask or reply…"
                            else -> "Ask Nightshift…"
                        }, color = Faint, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        input()
                    }
                },
            )
            IconButton(onClick = onSend, enabled = canSend,
                modifier = Modifier.size(48.dp).background(if (canSend) Action else SolidColor(Chip), CircleShape)) {
                Symbol(Glyph.Send, if (canSend) Color.White else Faint, 23.dp, "Send message")
            }
        }
    }
}

@Composable
internal fun NightField(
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
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = Periwinkle,
            unfocusedBorderColor = Stroke,
            focusedTextColor = Ink,
            unfocusedTextColor = Ink,
            cursorColor = Periwinkle,
            focusedContainerColor = Night,
            unfocusedContainerColor = Night,
            disabledContainerColor = Night,
        ),
        shape = FieldShape,
    )
}

@Composable
internal fun ErrorBanner(text: String, onDismiss: (() -> Unit)? = null) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(FieldShape)
            .background(Rose.copy(.14f))
            .padding(
                start = 14.dp,
                end = if (onDismiss != null) 4.dp else 14.dp,
                top = if (onDismiss != null) 2.dp else 10.dp,
                bottom = if (onDismiss != null) 2.dp else 10.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text,
            color = Rose,
            fontSize = 13.sp,
            modifier = Modifier.weight(1f).padding(vertical = if (onDismiss != null) 8.dp else 0.dp),
        )
        if (onDismiss != null) {
            IconButton(onClick = onDismiss) {
                Symbol(Glyph.Close, Rose, 18.dp, "Dismiss error")
            }
        }
    }
}

private fun originProblem(raw: String): String? {
    val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return "Enter a controller URL."
    val host = uri.host?.lowercase().orEmpty()
    val scheme = uri.scheme?.lowercase()
    val local = host == "localhost" || host == "127.0.0.1" || host == "10.0.2.2"
    if (host.isEmpty()) return "Enter a controller URL."
    if (scheme != "https" && !(scheme == "http" && local)) return "Use HTTPS."
    if (!uri.userInfo.isNullOrEmpty() || !uri.query.isNullOrEmpty() || !uri.fragment.isNullOrEmpty()) {
        return "Enter a bare origin with no credentials or query."
    }
    val path = uri.path.orEmpty()
    if (path.isNotEmpty() && path != "/") return "Enter a bare origin with no path."
    return null
}
