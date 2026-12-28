package pro.palash.nightshift

import android.net.Uri
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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

private val BRIEFING_LANGUAGES = listOf(
    "EN" to "en-IN",
    "Hinglish" to "hinglish",
    "हिन्दी" to "hi-IN",
    "मराठी" to "mr-IN",
    "தமிழ்" to "ta-IN",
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
        val focus = LocalFocusManager.current
        fun submit() {
            val origin = url.trim().trimEnd('/')
            val problem = originProblem(origin)
            localError = problem
            if (problem == null && !busy) {
                focus.clearFocus()
                connect(origin, password)
            }
        }
        Column(
            Modifier
                .fillMaxSize()
                .parchment()
                .displayCutoutPadding().statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 24.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                BrandMark(size = 40.dp)
                Spacer(Modifier.width(12.dp))
                Heading("Nightshift")
                Spacer(Modifier.weight(1f))
                Badge("v${BuildConfig.VERSION_NAME}", Title, fill = Accent)
            }
            Skyline("Connect your fleet", "Manage alerts by voice.")
            CardPanel {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Controller URL", color = Muted, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    NightField(
                        value = url,
                        onValue = { url = it; localError = null },
                        placeholder = "https://host.ts.net:8443",
                        enabled = !busy,
                        keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Password (optional)", color = Muted, fontSize = 12.sp, fontWeight = FontWeight.Medium)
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
                "Your password stays in memory for this session.",
                color = Muted,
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
    polling: Boolean = false,
    fullScreenSettings: (() -> Unit)?,
    channelWarning: String?,
    handsFree: Boolean,
    voiceStatus: String,
    audioLine: String?,
    preparing: Boolean,
    clipReady: Boolean,
    clipLimitReached: Boolean = false,
    position: () -> Pair<Int, Int>?,
    transcribing: Boolean,
    openPermissions: (() -> Unit)?,
    openNotificationSettings: (() -> Unit)? = null,
    deviceLocked: Boolean = false,
    onLockScreenAction: ((String) -> Unit)? = null,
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
    holdClip: () -> Unit,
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
        var elapsed by remember(recording) { mutableIntStateOf(0) }
        val list = rememberLazyListState()
        val pages = rememberSaveableStateHolder()
        var leaving by remember { mutableStateOf(false) }
        var menu by remember { mutableStateOf(false) }
        fun navigate(next: AppTab) {
            focus.clearFocus()
            tab = next
        }
        BackHandler(enabled = tab != AppTab.Chat && !WindowInsets.isImeVisible) { navigate(AppTab.Chat) }
        val locked = busy || offline || recording
        val remaining = pending?.let { max(0, ceil(it.expires - now).toInt()) } ?: 0
        val canReplay = room.live && !locked
        val hasAlert = room.phase == "ringing"

        LaunchedEffect(recording, clipReady, clipLimitReached) {
            if (!recording) {
                elapsed = 0
                return@LaunchedEffect
            }
            if (clipReady) {
                if (clipLimitReached) elapsed = CLIP_SECONDS
                return@LaunchedEffect
            }
            val startedAt = SystemClock.elapsedRealtime()
            elapsed = 0
            while (elapsed < CLIP_SECONDS) {
                delay(200)
                elapsed = ((SystemClock.elapsedRealtime() - startedAt) / 1000L)
                    .toInt()
                    .coerceIn(0, CLIP_SECONDS)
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
        LaunchedEffect(room.incidentId, room.serverEpoch) {
            if (room.transcript.isNotEmpty()) list.scrollToItem(0)
        }
        LaunchedEffect(pending?.id, hasAlert) {
            if (hasAlert || pending != null) {
                leaving = false
                menu = false
                focus.clearFocus()
            }
        }
        LaunchedEffect(hasAlert, room.incidentId, room.reminder?.id) {
            if (hasAlert) {
                focus.clearFocus()
                tab = AppTab.Chat
            }
        }

        val critical = room.services.any { !it.paused && it.status == "critical" }
        val (health, healthTint) = when {
            offline -> Block to BlockTint
            !room.monitor -> Muted to Accent
            critical -> Block to BlockTint
            room.monitor && (!room.agentOnline || !room.anyHostOnline) || room.hosts.any { !it.online } -> Confirm to ConfirmTint
            room.services.isNotEmpty() && room.services.all { it.paused || it.status == "unknown" } -> Confirm to ConfirmTint
            else -> Safe to SafeTint
        }
        LaunchedEffect(hasAlert, room.incidentId, room.reminder?.id, tab, resumed) {
            if (hasAlert && tab == AppTab.Chat && resumed) {
                withFrameNanos { }
                onRinging()
            }
        }
        if (leaving) {
            AlertDialog(
                onDismissRequest = { leaving = false },
                containerColor = Panel,
                titleContentColor = Title,
                textContentColor = Ink,
                title = { Text("Disconnect this phone?") },
                text = { Text("Background alerts and voice will stop on this phone. The controller will keep running.") },
                confirmButton = {
                    TextButton(enabled = !busy, onClick = { leaving = false; disconnect() }) {
                        Text("Disconnect", color = Block)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { leaving = false }) { Text("Stay connected", color = Title) }
                },
            )
        }
        BoxWithConstraints(
            Modifier.fillMaxSize().parchment().displayCutoutPadding().statusBarsPadding()
                .navigationBarsPadding().imePadding(),
            contentAlignment = Alignment.TopCenter,
        ) {
            if (deviceLocked) {
                if (room.phase == "ringing") {
                    Column(Modifier.widthIn(max = 720.dp).fillMaxSize()) {
                        IncomingCallView(
                            room = room,
                            locked = locked,
                            redacted = true,
                            event = { kind, value ->
                                if (onLockScreenAction != null) onLockScreenAction(kind)
                                else event(kind, value)
                            },
                        )
                    }
                } else {
                    Column(
                        Modifier.widthIn(max = 720.dp).fillMaxSize().padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        BrandMark(56.dp)
                        Heading("Nightshift")
                        Caption("Unlock to view incident details.", Muted)
                    }
                }
                return@BoxWithConstraints
            }
            val compact = maxWidth.value / LocalDensity.current.fontScale < 340
            val short = maxHeight < 470.dp
            Column(Modifier.widthIn(max = 720.dp).fillMaxSize()) {
                if (!short || !keyboard || tab != AppTab.Chat) Row(
                    Modifier.fillMaxWidth().padding(
                        start = if (compact) 12.dp else 18.dp,
                        end = 4.dp,
                        top = if (keyboard) 0.dp else 8.dp,
                        bottom = 5.dp,
                    ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (!compact) BrandMark(36.dp)
                    Column(Modifier.weight(1f).padding(start = if (compact) 0.dp else 11.dp)) {
                        Text(
                            "Nightshift", color = Title, fontSize = 18.sp, letterSpacing = (-.4).sp,
                            fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Dot(healthTint, pulse = health == Safe)
                            Text(
                                when {
                                    offline -> "Reconnecting"
                                    !room.monitor -> "Sandbox"
                                    critical -> "Check failing"
                                    !room.anyHostOnline -> "No hosts online"
                                    room.hosts.any { !it.online } -> "Host offline"
                                    !room.agentOnline -> "Waiting for agent"
                                    health == Confirm -> "No active readings"
                                    else -> "Connected"
                                },
                                color = health, fontSize = 12.sp, lineHeight = 16.sp,
                                maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (room.live) IconButton(onClick = toggleMute) {
                        Symbol(
                            if (muted) Glyph.Muted else Glyph.Audio,
                            if (muted) Confirm else Ink,
                            22.dp,
                            if (muted) "Unmute spoken replies" else "Mute spoken replies",
                        )
                    }
                    val (alertText, alertTint) = when {
                        !alerts -> Muted to Muted
                        polling -> Title to Accent
                        connected -> Safe to SafeTint
                        else -> Confirm to ConfirmTint
                    }
                    Box(
                        Modifier.heightIn(min = 48.dp).clip(Pill).clickable(
                            !locked, role = Role.Button,
                            onClickLabel = if (alerts) "Stop background alerts" else "Enable background alerts",
                            onClick = toggleAlerts,
                        ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Row(
                            Modifier.clip(Pill)
                                .background(if (!alerts) Control else alertTint.copy(alpha = 0.12f))
                                .border(1.dp, if (!alerts) Stroke else alertTint.copy(alpha = 0.24f), Pill)
                                .padding(horizontal = if (compact) 8.dp else 10.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Symbol(Glyph.Bell, alertText, 16.dp)
                            Text(
                                if (!alerts) "Off" else if (polling) "Poll" else if (connected) "On" else "Sync",
                                color = alertText, fontSize = 13.sp, maxLines = 1, softWrap = false,
                            )
                        }
                    }
                    Box {
                        IconButton(onClick = { menu = true }) { Symbol(Glyph.More, Muted, 24.dp, "Session options") }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, containerColor = Panel) {
                            if (!room.monitor && room.phase != "standby") {
                                DropdownMenuItem(
                                    text = { Text("Reset sandbox", color = Ink) }, enabled = !locked,
                                    leadingIcon = { Symbol(Glyph.History, Title) },
                                    onClick = { menu = false; event("reset", "") },
                                )
                            }
                            DropdownMenuItem(
                                text = { Text("Disconnect", color = Block) }, enabled = !busy,
                                leadingIcon = { Symbol(Glyph.Exit, Block) },
                                onClick = { menu = false; leaving = true },
                            )
                        }
                    }
                }
                if ((!keyboard || tab != AppTab.Chat) && !(short && pending != null)) {
                    NavigationTabs(tab, critical, pending != null || room.durable?.tasks?.any { it.active } == true, ::navigate)
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp), color = Title, trackColor = Raised)
                else HorizontalDivider(thickness = 1.dp, color = Stroke)
                if (tab != AppTab.Chat && room.phase != "standby") {
                    StickyCallStrip(room, locked, event) { tab = AppTab.Chat }
                }
                // Inner warm parchment canvas
                Box(Modifier.weight(1f).fillMaxWidth().background(CanvasBg)) {
                    pages.SaveableStateProvider(tab.name) {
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
                                    offline = offline,
                                    alerts = alerts,
                                    fullScreenSettings = fullScreenSettings,
                                    onMonitors = { navigate(AppTab.Monitors) },
                                    draftLength = draft.length,
                                    onSuggestion = { suggestion ->
                                        if (!room.monitor) event("trigger", suggestion)
                                        else draft = listOf(draft.trimEnd(), suggestion)
                                            .filter(String::isNotEmpty).joinToString(" ")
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
                                    onGoToChat = { navigate(AppTab.Chat) },
                                )
                            }
                            AppTab.Activity -> {
                                ActivityTab(
                                    room = room,
                                    alerts = alerts,
                                    connected = connected,
                                    polling = polling,
                                    locked = locked,
                                    toggleAlerts = toggleAlerts,
                                    fullScreenSettings = fullScreenSettings,
                                    channelWarning = channelWarning,
                                )
                            }
                        }
                    }
                }

                // Keep all actions reachable on short screens, including split-screen
                // with the keyboard open and a pending approval, while keeping transcript visible.
                val maxBottomHeight = this@BoxWithConstraints.maxHeight * if (short || keyboard) 0.58f else 0.48f
                Column(
                    Modifier.fillMaxWidth()
                        .background(Frame)
                        .heightIn(max = maxBottomHeight)
                        .verticalScroll(rememberScrollState(), reverseScrolling = true),
                ) {
                    if (error != null) {
                        Box(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                            ErrorBanner(error, onDismiss = if (offline) null else onDismissError)
                        }
                    }

                    if (openPermissions != null && !offline) {
                        TextButton(onClick = openPermissions, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                            Text("Open microphone settings", color = Title)
                        }
                    }
                    if (openNotificationSettings != null && !offline) {
                        TextButton(onClick = openNotificationSettings, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                            Text("Open notification settings", color = Title)
                        }
                    }
                    if (pending != null) key(pending.id) {
                        ApprovalBar(
                            pending = pending,
                            remaining = remaining,
                            enabled = !locked && remaining > 0,
                            maxLabelHeight = this@BoxWithConstraints.maxHeight * .22f,
                            changed = approvalChanged,
                            approve = { event("approve", "") },
                            deny = { event("deny", "") },
                        )
                    }

                    if (audioLine != null) key(audioLine) { PlaybackBar(preparing, position, stopSpeaking) }
                    if (transcribing) {
                        Caption("Transcribing voice message…", Title, modifier = Modifier.padding(horizontal = 18.dp, vertical = 4.dp))
                    }
                    val briefing = tab == AppTab.Chat && room.monitor && room.phase == "standby" && pending == null
                    val showVoice = tab == AppTab.Chat && !keyboard && (pending == null || !short) &&
                        (room.supportsVoice || briefing)
                    if (!recording && (handsFree || showVoice)) {
                        VoiceControls(
                            enabled = handsFree,
                            status = voiceStatus,
                            muted = muted,
                            locked = locked,
                            voice = room.supportsVoice,
                            briefing = briefing,
                            defaultLang = room.briefing?.lang,
                            onBriefing = onBriefing,
                        ) {
                            focus.clearFocus()
                            toggleHandsFree()
                        }
                    }
                    if (recording) {
                        RecordingBar(elapsed, clipReady, holdClip, sendClip, discard)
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
                                    focus.clearFocus()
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
    }
}

@Composable
private fun NavigationTabs(current: AppTab, critical: Boolean, activity: Boolean, onSelect: (AppTab) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
        AppTab.entries.forEach { tab ->
            val active = current == tab
            val dot = when (tab) {
                AppTab.Monitors -> BlockTint.takeIf { critical }
                AppTab.Activity -> ConfirmTint.takeIf { activity }
                else -> null
            }
            Box(
                Modifier.weight(1f).semantics { selected = active }
                    .clickable(role = Role.Tab) { onSelect(tab) }.heightIn(min = 48.dp)
                    .padding(horizontal = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (active && LocalDensity.current.fontScale < 1.25f) Symbol(tab.icon, Title, 18.dp)
                    Text(
                        tab.label, color = if (active) Title else Muted, fontSize = 14.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, false),
                    )
                    if (dot != null) Box(Modifier.size(6.dp).clip(CircleShape).background(dot))
                }
                if (active) Box(
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth(.72f)
                        .height(2.5.dp).clip(Pill).background(Title),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChatTab(
    room: Room, list: LazyListState, locked: Boolean, canReplay: Boolean, audioLine: String?,
    event: (String, String) -> Unit, replay: (String) -> Unit,
    offline: Boolean, alerts: Boolean, fullScreenSettings: (() -> Unit)?,
    onMonitors: () -> Unit, draftLength: Int, onSuggestion: (String) -> Unit,
) {
    if (room.phase == "ringing") {
        IncomingCallView(room, locked, event)
        return
    }
    Column(Modifier.fillMaxSize()) {
        PhaseBanner(room, locked, event)
        if (alerts && fullScreenSettings != null) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
                    .clip(FieldShape).background(ConfirmTint.copy(alpha = 0.12f))
                    .border(1.dp, ConfirmTint.copy(alpha = 0.30f), FieldShape)
                    .padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "Full-screen calls are off. Android will still show a notification.",
                    color = Confirm, fontSize = 12.sp, lineHeight = 16.sp, modifier = Modifier.weight(1f),
                )
                TextButton(onClick = fullScreenSettings, enabled = !locked) {
                    Text(
                        "Settings",
                        color = if (locked) Muted.copy(alpha = 0.6f) else Confirm,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
        val standby = room.phase == "standby"
        val empty = room.transcript.isEmpty()
        val scope = rememberCoroutineScope()
        val atLatest by remember(list) { derivedStateOf { !list.canScrollBackward } }
        val last = room.transcript.lastOrNull()?.id
        var seen by rememberSaveable { mutableStateOf(last) }
        // LazyColumn keeps its first visible key when rows arrive. Follow the
        // newest reply only if the reader was already at the end.
        val follow = remember(last) { atLatest }
        LaunchedEffect(last) { if (!empty && follow) list.scrollToItem(0) }
        LaunchedEffect(atLatest, last) { if (atLatest) seen = last }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(
                state = if (empty) rememberLazyListState() else list,
                modifier = Modifier.fillMaxSize(), reverseLayout = !empty,
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp, Alignment.Top),
            ) {
                items(room.transcript.asReversed(), key = { it.id }) { line ->
                    ChatMessageRow(line, canReplay, audioLine == line.id) { replay(line.id) }
                }
                if (standby && (room.monitor || empty)) item {
                    val checks = room.services.filterNot { it.paused }
                    val failures = checks.count { it.status == "critical" }
                    val online = room.hosts.count { it.online }
                    val title = when {
                        offline -> "Last known state"
                        !room.monitor -> "Sandbox ready"
                        failures > 0 -> if (failures == 1) "1 check failing" else "$failures checks failing"
                        !room.anyHostOnline || !room.agentOnline -> "Waiting for agent"
                        online < room.hosts.size -> "Host offline"
                        checks.isEmpty() -> "On standby"
                        checks.all { it.status == "healthy" } -> "All checks passing"
                        else -> "Waiting for checks"
                    }
                    val detail = if (!room.monitor) "Try a call without touching live services."
                    else listOfNotNull(
                        if (room.hosts.isEmpty()) null else if (room.hosts.size == 1) "1 host" else "$online of ${room.hosts.size} online",
                        if (checks.size == 1) "1 active check" else "${checks.size} active checks",
                    ).joinToString(" · ")
                    Skyline(title, detail, if (room.monitor) onMonitors else null)
                }
                if (empty && standby && room.monitor && !offline) {
                    room.hosts.singleOrNull()?.takeIf { host ->
                        host.online && host.metricsAvailable &&
                            (host.cpuPct != null || host.memPct != null || host.diskPct != null)
                    }?.let { host -> item { HostSummary(host) } }
                }
                if (empty && standby && room.pending == null) {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Caption(if (room.monitor) "Start a conversation" else "Simulate an incident", Title)
                            if (room.monitor) {
                                listOf(
                                    Glyph.Pulse to "What's using CPU right now?",
                                    Glyph.Server to "List monitors",
                                    Glyph.Plus to "Watch disk 90%",
                                ).forEach { (icon, prompt) ->
                                    Suggestion(icon, prompt, Accent, !locked && draftLength + prompt.length < 400) {
                                        onSuggestion(prompt)
                                    }
                                }
                            } else {
                                Scenarios.forEach { (key, label, code) ->
                                    Suggestion(
                                        Glyph.Pulse, "$label · $code",
                                        when (key) {
                                            "nginx_502" -> BlockTint
                                            "cpu_99" -> Accent
                                            else -> ConfirmTint
                                        },
                                        !locked,
                                    ) { onSuggestion(key) }
                                }
                            }
                        }
                    }
                }
            }
            if (!atLatest && !empty) {
                FilledTonalButton(
                    onClick = { scope.launch { list.animateScrollToItem(0) } },
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp),
                    border = BorderStroke(1.dp, Edge),
                    colors = ButtonDefaults.filledTonalButtonColors(containerColor = Control, contentColor = Ink),
                ) {
                    Symbol(Glyph.Down, Title, 18.dp)
                    Spacer(Modifier.width(6.dp))
                    Text(if (seen == last) "Latest" else "New messages")
                }
            }
        }
        if (room.phase == "active" && room.pending == null && !WindowInsets.isImeVisible && !locked) {
            val quickReplies = listOfNotNull("Check status", room.repair?.takeIf { it.isNotBlank() }).distinct()
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                quickReplies.forEach { reply ->
                    Choice(reply, false, !locked, Title) { event("say", reply) }
                }
            }
        }
    }
}

@Composable
private fun Suggestion(icon: Glyph, text: String, tone: Color, enabled: Boolean, click: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(FieldShape).background(Panel)
            .border(1.dp, Stroke, FieldShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = click).padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Symbol(icon, if (enabled) tone else Faint)
        Text(
            text, Modifier.weight(1f),
            color = if (enabled) Ink else Muted.copy(alpha = 0.6f),
            fontSize = 15.sp, lineHeight = 21.sp,
        )
        Symbol(Glyph.Next, Faint, 16.dp)
    }
}

@Composable
private fun IncomingCallView(
    room: Room,
    locked: Boolean,
    event: (String, String) -> Unit,
    redacted: Boolean = false,
) {
    Column(Modifier.fillMaxSize().padding(horizontal = 18.dp).padding(bottom = 18.dp)) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val size = (maxHeight * .37f).coerceIn(72.dp, 178.dp)
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                CallOrb(incoming = true, diameter = size)
                Badge("Incoming alert", Block, pulse = true, fill = BlockTint)
                if (redacted) {
                    Text(
                        "Nightshift", color = Title, fontSize = 28.sp, fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center, letterSpacing = (-.6).sp,
                    )
                    Text(
                        "Incident alert · Unlock to view", color = Muted, fontSize = 14.sp,
                        lineHeight = 21.sp, textAlign = TextAlign.Center,
                    )
                } else {
                    Text(
                        room.alertTitle, color = Title, fontSize = 28.sp, fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center, letterSpacing = (-.6).sp,
                    )
                    room.incidentHostId?.takeIf { it != room.alertTitle }?.let { Caption(it, Muted, mono = true) }
                    room.failingService?.detail?.takeIf { it.isNotBlank() }?.let {
                        Text(
                            it, color = Muted, fontSize = 14.sp, lineHeight = 21.sp,
                            textAlign = TextAlign.Center, maxLines = 3, overflow = TextOverflow.Ellipsis,
                        )
                    }
                    room.reminder?.let {
                        Badge(it.message.ifBlank { "Missed call reminder" }, Confirm, maxLines = 2, fill = ConfirmTint)
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(
                onClick = { event("hangup", "") }, enabled = !locked,
                modifier = Modifier.weight(1f).heightIn(min = 56.dp),
                contentPadding = PaddingValues(6.dp),
                border = BorderStroke(1.dp, BlockTint.copy(alpha = 0.28f)),
                colors = ButtonDefaults.buttonColors(
                    containerColor = BlockTint.copy(alpha = 0.12f),
                    contentColor = Block,
                    disabledContainerColor = Raised,
                    disabledContentColor = Muted.copy(alpha = 0.6f),
                ),
            ) {
                Symbol(Glyph.Hangup, LocalContentColor.current, 20.dp)
                Spacer(Modifier.width(7.dp))
                Text("Decline", fontWeight = FontWeight.SemiBold)
            }
            Button(
                onClick = { event("answer", "") }, enabled = !locked,
                modifier = Modifier.weight(1f).heightIn(min = 56.dp),
                contentPadding = PaddingValues(6.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Safe,
                    contentColor = Panel,
                    disabledContainerColor = Raised,
                    disabledContentColor = Muted.copy(alpha = 0.6f),
                ),
            ) {
                Symbol(Glyph.Phone, LocalContentColor.current, 19.dp)
                Spacer(Modifier.width(7.dp))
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
    val (label, textTone, tint) = when (room.phase) {
        "ringing" -> Triple("Incoming · ${room.alertTitle}", Block, BlockTint)
        "active" -> Triple("On call · ${room.alertTitle}", Safe, SafeTint)
        "investigating" -> Triple("Diagnosing · ${room.alertTitle}", Confirm, ConfirmTint)
        "verifying" -> Triple("Verifying · ${room.monitorSuccesses.coerceIn(0, 3)}/3", Safe, SafeTint)
        "paused" -> Triple("Call paused · ${room.alertTitle}", Confirm, ConfirmTint)
        "recovered" -> Triple("Recovered · ${room.resolvedTitle ?: room.alertTitle}", Safe, SafeTint)
        else -> return
    }
    Row(
        Modifier.fillMaxWidth().background(tint.copy(alpha = 0.10f))
            .border(1.dp, tint.copy(alpha = 0.24f))
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Dot(tint, pulse = ringing || room.phase == "active")
        Text(
            label, color = textTone, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
        )
        if (ringing) {
            TextButton(
                onClick = { event("hangup", "") }, enabled = !locked,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                modifier = Modifier.background(BlockTint.copy(alpha = 0.14f), Pill),
            ) {
                Text("Decline", color = if (locked) Muted.copy(alpha = 0.6f) else Block, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
            TextButton(
                onClick = { event("answer", "") }, enabled = !locked,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                modifier = Modifier.background(if (locked) Raised else Safe, Pill),
            ) {
                Text("Answer", color = if (locked) Muted.copy(alpha = 0.6f) else Panel, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
        } else {
            TextButton(
                onClick = onViewCall,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                modifier = Modifier.background(tint.copy(alpha = 0.14f), Pill),
            ) {
                Text(
                    if (room.phase == "active") "View call" else "View",
                    color = textTone, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

@Composable
private fun PhaseBanner(room: Room, locked: Boolean, event: (String, String) -> Unit) {
    val (label, textTone, tint) = when (room.phase) {
        "active" -> Triple("On call · ${room.alertTitle}", Safe, SafeTint)
        "investigating" -> Triple("Diagnosing failure…", Confirm, ConfirmTint)
        "verifying" -> Triple("Verifying recovery · ${room.monitorSuccesses.coerceIn(0, 3)}/3", Safe, SafeTint)
        "paused" -> Triple("Call ended · incident still open", Confirm, ConfirmTint)
        "recovered" -> Triple(room.resolvedTitle?.let { "Recovered · $it" } ?: "Service restored", Safe, SafeTint)
        else -> return
    }
    Row(
        Modifier
            .fillMaxWidth()
            .background(tint.copy(alpha = 0.08f))
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (room.phase == "active") CallOrb(diameter = 38.dp) else Dot(tint)
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                label, color = textTone, fontSize = 13.sp, fontWeight = FontWeight.Medium,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            if (!room.triage.isNullOrBlank() && room.phase in setOf("active", "investigating", "verifying", "paused")) {
                Text(
                    room.triage, color = Muted, fontSize = 12.sp, lineHeight = 16.sp,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (room.phase == "active") {
            TextButton(onClick = { event("hangup", "") }, enabled = !locked) {
                Text("End call", color = if (locked) Muted.copy(alpha = 0.6f) else Block)
            }
        } else if (room.phase == "paused") {
            Text(
                "Call back",
                color = if (locked) Muted.copy(alpha = 0.6f) else Title,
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
                color = if (locked) Muted.copy(alpha = 0.6f) else Safe,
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
        val bubbleShape = RoundedCornerShape(19.dp, 19.dp, 5.dp, 19.dp)
        Box(Modifier.fillMaxWidth().padding(start = 38.dp), contentAlignment = Alignment.CenterEnd) {
            SelectionContainer {
                Text(
                    line.text, color = Ink, fontSize = 16.sp, lineHeight = 23.sp,
                    modifier = Modifier.clip(bubbleShape)
                        .background(Active)
                        .border(1.dp, Stroke, bubbleShape)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                )
            }
        }
        return
    }
    val clipboard = LocalClipboardManager.current
    var copied by remember(line.id) { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(1700); copied = false } }
    Column(Modifier.fillMaxWidth().padding(horizontal = 3.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            BrandMark(25.dp)
            Text(line.speaker, color = Title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        }
        Spacer(Modifier.height(9.dp))
        SelectionContainer {
            Text(line.text, color = Ink, fontSize = 16.sp, lineHeight = 24.sp, letterSpacing = .05.sp)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (line.speaker == "Nightshift" && (canReplay || playing)) {
                val tone = if (playing) Block else Title
                TextButton(
                    onClick = onReplay, contentPadding = PaddingValues(horizontal = 8.dp),
                    colors = ButtonDefaults.textButtonColors(contentColor = tone),
                ) {
                    Symbol(if (playing) Glyph.Stop else Glyph.Audio, tone, 17.dp)
                    Spacer(Modifier.width(6.dp))
                    Text(if (playing) "Stop" else "Listen", fontSize = 14.sp)
                }
            }
            TextButton(
                onClick = {
                    clipboard.setText(AnnotatedString(line.text))
                    copied = true
                },
                contentPadding = PaddingValues(horizontal = 8.dp),
            ) {
                val tone = if (copied) Safe else Muted
                Symbol(if (copied) Glyph.Check else Glyph.Copy, tone, 16.dp)
                Spacer(Modifier.width(6.dp))
                Text(if (copied) "Copied" else "Copy", color = tone, fontSize = 14.sp)
            }
        }
    }
}

@Composable
private fun ApprovalBar(
    pending: Approval,
    remaining: Int,
    maxLabelHeight: Dp,
    enabled: Boolean,
    changed: Boolean,
    approve: () -> Unit,
    deny: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .background(Panel)
            .background(ConfirmTint.copy(alpha = 0.10f))
            .border(1.dp, ConfirmTint.copy(alpha = 0.34f))
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (changed) {
            Caption("Approval changed — review the new request before replying.", Confirm)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                pending.label.trimEnd('?') + "?",
                color = Ink,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f).heightIn(max = maxLabelHeight)
                    .verticalScroll(rememberScrollState()).padding(end = 10.dp),
            )
            Text(
                if (remaining == 0) "Expired" else "${remaining}s",
                color = if (remaining <= 10) Block else Confirm,
                fontSize = 12.sp,
                fontFamily = Mono,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(
                onClick = deny,
                enabled = enabled,
                border = BorderStroke(1.dp, Edge),
                shape = Pill,
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = Control,
                    contentColor = Ink,
                    disabledContainerColor = Raised,
                    disabledContentColor = Muted.copy(alpha = 0.6f),
                ),
                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
            ) {
                Text("Cancel", fontSize = 14.sp)
            }
            Button(
                onClick = approve,
                enabled = enabled,
                shape = Pill,
                border = BorderStroke(1.dp, if (enabled) Confirm.copy(alpha = 0.28f) else Stroke),
                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = ConfirmFill,
                    contentColor = Ink,
                    disabledContainerColor = Raised,
                    disabledContentColor = Muted.copy(alpha = 0.6f),
                ),
            ) {
                Text("Approve", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            }
        }
    }
}

@Composable
private fun RecordingBar(elapsed: Int, ready: Boolean, hold: () -> Unit, sendClip: () -> Unit, discard: () -> Unit) {
    val (textTone, tint) = if (ready) Safe to SafeTint else Block to BlockTint
    Column(
        Modifier.padding(12.dp).fillMaxWidth().clip(GroupShape).background(Panel)
            .border(1.dp, tint.copy(alpha = 0.36f), GroupShape).padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            Dot(tint, pulse = !ready)
            Text(
                if (ready) "Clip ready" else "Recording", Modifier.weight(1f), color = textTone,
                fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
            )
            Caption("${elapsed}s / ${CLIP_SECONDS}s", Ink, mono = true)
        }
        LinearProgressIndicator(
            progress = { elapsed.toFloat() / CLIP_SECONDS },
            modifier = Modifier.fillMaxWidth(),
            color = tint, trackColor = Raised,
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            TextButton(onClick = discard, modifier = Modifier.weight(1f), contentPadding = PaddingValues(4.dp)) {
                Text("Discard", color = Muted)
            }
            if (!ready) TextButton(
                onClick = hold, modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(4.dp),
            ) { Text("Stop", color = Block) }
            Primary("Send", true, Modifier.weight(1.15f), onClick = sendClip)
        }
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
            .clip(FieldShape).background(Raised).border(1.dp, Edge, FieldShape)
            .padding(start = 14.dp, end = 5.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (preparing) CircularProgressIndicator(Modifier.size(20.dp), color = Title, strokeWidth = 2.dp)
        else SpeakingWave()
        Column(Modifier.weight(1f)) {
            Text(
                if (preparing) "Loading audio…" else "Speaking", color = Ink,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
            )
            timing?.takeIf { it.second > 0 }?.let { (elapsed, total) ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Caption("${time(elapsed)} / ${time(total)}", mono = true)
                    LinearProgressIndicator(
                        progress = { elapsed.toFloat() / total },
                        modifier = Modifier.weight(1f),
                        color = Title, trackColor = Active,
                    )
                }
            }
        }
        TextButton(onClick = stop, colors = ButtonDefaults.textButtonColors(contentColor = Block)) {
            Symbol(Glyph.Stop, Block, 18.dp)
            Spacer(Modifier.width(6.dp))
            Text("Stop", fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun VoiceControls(
    enabled: Boolean,
    status: String,
    muted: Boolean,
    locked: Boolean,
    voice: Boolean,
    briefing: Boolean,
    defaultLang: String?,
    onBriefing: (String) -> Unit,
    toggle: () -> Unit,
) {
    val initialLang = defaultLang?.takeIf { code -> BRIEFING_LANGUAGES.any { it.second == code } } ?: "en-IN"
    var selectedLang by rememberSaveable(defaultLang) { mutableStateOf(initialLang) }
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 2.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (briefing && !enabled) {
                Row(
                    Modifier.heightIn(min = 40.dp).clip(Pill)
                        .background(if (locked) Raised else Control)
                        .border(1.dp, Stroke, Pill)
                        .clickable(enabled = !locked, role = Role.Button) { onBriefing(selectedLang) }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (LocalDensity.current.fontScale <= 1.15f) {
                        Symbol(Glyph.Sun, if (locked) Faint else ConfirmTint, 17.dp)
                    }
                    Text(
                        "Briefing",
                        color = if (locked) Muted.copy(alpha = 0.6f) else Ink,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
            if (voice) {
                val tone = if (enabled) Safe else Title
                Row(
                    Modifier.weight(1f).clip(Pill)
                        .toggleable(enabled, enabled = enabled || !locked, role = Role.Switch, onValueChange = { toggle() })
                        .heightIn(min = 44.dp).padding(horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                ) {
                    if (enabled) {
                        Dot(SafeTint, pulse = true)
                        Text(
                            if (muted) "$status · Muted" else status,
                            color = tone, modifier = Modifier.weight(1f), fontSize = 13.sp,
                        )
                    }
                    Text(
                        "Hands-free", color = tone, fontSize = 13.sp, fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f, fill = false), textAlign = TextAlign.End,
                        maxLines = 1, softWrap = false,
                    )
                    Switch(
                        checked = enabled, onCheckedChange = null, enabled = enabled || !locked,
                        colors = SwitchDefaults.colors(
                            checkedTrackColor = SafeTint,
                            checkedThumbColor = Panel,
                            uncheckedTrackColor = Control,
                            uncheckedThumbColor = Muted,
                            uncheckedBorderColor = Edge,
                        ),
                    )
                }
            }
        }
        if (briefing && !enabled) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BRIEFING_LANGUAGES.forEach { (label, code) ->
                    Choice(
                        label = label,
                        selected = selectedLang == code,
                        enabled = !locked,
                        tone = Title,
                        minHeight = 38.dp,
                    ) { selectedLang = code }
                }
            }
        }
    }
}

@Composable
private fun UnifiedComposer(
    room: Room, draft: String, onDraft: (String) -> Unit, locked: Boolean,
    mic: () -> Unit, onSend: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val canSend = !locked && draft.isNotBlank()
    val micEnabled = room.supportsVoice && !locked
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
        if (draft.length >= 360) Caption("${draft.length} / 400 characters", Confirm, mono = true)
        if (!room.live) Caption(
            "Voice is off on this controller. You can still type.", Confirm,
            modifier = Modifier.padding(start = 6.dp, bottom = 6.dp),
        )
        Row(
            Modifier.fillMaxWidth().clip(GroupShape).background(Panel)
                .border(1.dp, if (focused) Focus else if (locked) Stroke else Edge, GroupShape)
                .padding(horizontal = 6.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            IconButton(
                onClick = mic, enabled = micEnabled,
                modifier = Modifier.size(48.dp)
                    .background(if (micEnabled) PrimaryFill else Raised, CircleShape)
                    .border(1.dp, if (micEnabled) PrimaryEdge else Stroke, CircleShape),
            ) {
                Symbol(
                    Glyph.Mic,
                    if (micEnabled) Ink else Faint,
                    22.dp,
                    if (room.supportsVoice) "Record voice message" else "Voice unavailable",
                )
            }
            BasicTextField(
                value = draft, onValueChange = onDraft, enabled = !locked,
                maxLines = 3, textStyle = TextStyle(color = Ink, fontSize = 15.sp, lineHeight = 21.sp),
                cursorBrush = SolidColor(Focus),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { if (canSend) onSend() }),
                modifier = Modifier.weight(1f).onFocusChanged { focused = it.isFocused }
                    .semantics { contentDescription = "Message Nightshift" },
                decorationBox = { input ->
                    Box(Modifier.fillMaxWidth().heightIn(min = 48.dp), contentAlignment = Alignment.CenterStart) {
                        if (draft.isEmpty()) Text(
                            when {
                                room.pending != null -> "Your decision…"
                                room.phase == "active" -> "Ask or reply…"
                                else -> "Ask Nightshift…"
                            },
                            color = Muted, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        input()
                    }
                },
            )
            IconButton(
                onClick = onSend, enabled = canSend,
                modifier = Modifier.size(48.dp)
                    .background(if (canSend) PrimaryFill else Raised, CircleShape)
                    .border(1.dp, if (canSend) PrimaryEdge else Stroke, CircleShape),
            ) {
                Symbol(Glyph.Send, if (canSend) Ink else Faint, 21.dp, "Send message")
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
    var revealed by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onValue,
        modifier = Modifier.fillMaxWidth(),
        enabled = enabled,
        singleLine = true,
        placeholder = { Text(placeholder, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        trailingIcon = if (!password) null else ({
            IconButton(enabled = enabled, onClick = { revealed = !revealed }) {
                Symbol(
                    if (revealed) Glyph.Hide else Glyph.Eye, Muted, 21.dp,
                    if (revealed) "Hide password" else "Show password",
                )
            }
        }),
        visualTransformation = if (password && !revealed) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = keyboard,
        keyboardActions = KeyboardActions(onDone = { onDone?.invoke() }),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = Focus,
            unfocusedBorderColor = Edge,
            disabledBorderColor = Stroke,
            focusedTextColor = Ink,
            unfocusedTextColor = Ink,
            disabledTextColor = Muted,
            cursorColor = Focus,
            focusedContainerColor = CanvasBg,
            unfocusedContainerColor = CanvasBg,
            disabledContainerColor = Raised,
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
            .background(BlockTint.copy(alpha = 0.11f))
            .border(1.dp, BlockTint.copy(alpha = 0.28f), FieldShape)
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
            color = Block,
            fontSize = 13.sp,
            modifier = Modifier.weight(1f).padding(vertical = if (onDismiss != null) 8.dp else 0.dp),
        )
        if (onDismiss != null) {
            IconButton(onClick = onDismiss) {
                Symbol(Glyph.Close, Block, 18.dp, "Dismiss error")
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
