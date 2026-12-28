package pro.palash.nightshift

import android.Manifest.permission.RECORD_AUDIO
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.os.Bundle
import android.os.Build
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.Manifest.permission.POST_NOTIFICATIONS
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.ViewModelProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock

class MainActivity : ComponentActivity() {
    private val session by lazy { ViewModelProvider(this)[SessionHolder::class.java] }
    private val voice by lazy { Voice(this) }
    private val recorder by lazy { HandsFreeRecorder(this) }
    private val notices by lazy { AlertNotifications(this) }
    private val client get() = session.client
    private val room get() = session.room
    private val offline get() = session.offline
    private var error: String?
        get() = session.error
        set(value) { session.error = value }
    private var busy by mutableStateOf(false)
    private var resumed by mutableStateOf(false)
    private var recording by mutableStateOf<Room?>(null)
    private var handsFree by mutableStateOf(false)
    private var hearing by mutableStateOf(false)
    private var audioLine by mutableStateOf<String?>(null)
    private val isSpeaking get() = audioLine != null && !preparing
    private var permissionDenied by mutableStateOf(false)
    private var heldClip by mutableStateOf<ByteArray?>(null)
    private var preparing by mutableStateOf(false)
    private var replaying = false
    private var transcribing by mutableStateOf(false)
    private var needsFullScreenAccess by mutableStateOf(false)
    private var channelWarning by mutableStateOf<String?>(null)
    private var playback: Job? = null
    private var singleShot: Job? = null
    private var listener: Job? = null
    private var startingRecording = false
    private var pendingStop: Boolean? = null
    private var suppressListen = false
    private var voiceGeneration = 0
    private var permissionRoom: Room? = null
    private var requestHandsFree = false
    private val permission = registerForActivityResult(RequestPermission()) { granted ->
        val requested = permissionRoom
        permissionRoom = null
        permissionDenied = !granted
        if (!granted) error = "Allow microphone access in Permissions to use voice."
        else if (requested != null && canRecordAgainst(requested, room) && visible && !offline && !busy)
            startRecording(requested, requestHandsFree)
    }
    private val notifications = registerForActivityResult(RequestPermission()) { granted ->
        if (granted) enableAlerts() else error = "Allow notifications to receive background alerts."
    }
    private val visible get() = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        setContent {
            val current = room
            if (current == null) {
                ConnectScreen(session.origin, session.connecting || client != null, error, session::connect)
            } else {
                val status = when {
                    !handsFree -> "Off"
                    hearing -> "Hearing you…"
                    busy || preparing -> "Processing…"
                    isSpeaking -> "Speaking…"
                    else -> "Listening…"
                }
                IncidentScreen(
                    current, busy, offline, if (offline) "Connection lost. Reconnecting…" else error,
                    recording != null, { kind, value -> send(current, kind, value) },
                    { mic(current) }, { finishRecording() }, ::stopAudio, { id ->
                        if (audioLine == id) stopSpeaking() else play(id, explicit = true)
                    }, ::disconnect,
                    Shift.api != null, Shift.connected, ::toggleAlerts,
                    fullScreenSettings = if (needsFullScreenAccess) ::openFullScreenSettings else null,
                    channelWarning = channelWarning,
                    handsFree = handsFree, voiceStatus = status, audioLine = audioLine, preparing = preparing,
                    clipReady = heldClip != null, muted = session.muted,
                    position = voice::playbackPosition, transcribing = transcribing,
                    openPermissions = if (!permissionDenied) null else ({
                        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                    }),
                    toggleHandsFree = { if (handsFree) disableHandsFree() else mic(current, true) },
                    toggleMute = {
                        session.toggleMute()
                        if (session.muted) stopSpeaking()
                    },
                    stopSpeaking = ::stopSpeaking,
                    onRinging = { if (resumed) acknowledge(current) },
                    resumed = resumed,
                    onMonitorPrompt = { text, done ->
                        val pendingKind = if (current.pending != null) pendingReplyKind(text) else null
                        if (pendingKind != null) send(current, pendingKind, onDone = done)
                        else request(current, speak = handsFree, onDone = { done(it == null) }) { it.promptMonitor(current, text) }
                    },
                    onMonitorAction = { id, action, seconds ->
                        request(current) { api ->
                            if (action == "pause") api.pauseMonitor(id, current.revision, seconds)
                            else api.monitorAction(current, id, action)
                        }
                    },
                    onSay = { text, done ->
                        val pendingKind = if (current.pending != null) pendingReplyKind(text) else null
                        if (pendingKind != null) send(current, pendingKind, onDone = done)
                        else send(current, "say", text, onDone = done)
                    },
                    onBriefing = { lang -> request(current, speak = true) { it.briefing(lang) } },
                    onAdd = { spec, done ->
                        request(current, onDone = done) {
                            it.addMonitor(spec.name, spec.kind, spec.target, spec.interval, spec.threshold, spec.mount)
                        }
                    },
                    holdClip = { finishRecording(hold = true) },
                    onDismissError = if (offline) null else ({ error = null; permissionDenied = false }),
                )
            }
            // Keep actions queued across unlock, rotation and slow foreground requests.
            LaunchedEffect(Shift.action, resumed, busy, client) {
                val action = Shift.action ?: return@LaunchedEffect
                if (resumed && !busy) handleAction(action)
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { snapshotFlow { room }.collect { syncAudio() } }
                while (isActive) {
                    val api = client
                    if (api != null && !api.isExpired && !session.connecting && !busy) refresh(api)
                    delay(2000)
                }
            }
        }
    }

    private var audioRoom: Room? = null

    private fun syncAudio() {
        val previous = audioRoom
        val next = room
        if (next === previous) return
        audioRoom = next
        if (next == null || previous?.phase != next.phase || previous.incidentId != next.incidentId ||
            previous.serverEpoch != next.serverEpoch ||
            (previous.supportsVoice && !next.supportsVoice)) {
            stopAudio()
        } else if (recording?.let { !canRecordAgainst(it, next) } == true) {
            error = "Incident changed. Recording discarded."
            stopAudio()
        } else if (previous.pending?.id != next.pending?.id) {
            pauseListening()
            stopSpeaking(resumeListening = false)
            listen()
        }
        if (next?.phase != "ringing") Shift.acknowledged = null
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        Shift.resumed = true
        needsFullScreenAccess = !notices.fullScreenAllowed()
        channelWarning = notices.channelWarning()
        if (permissionDenied && hasMicPermission()) {
            permissionDenied = false
            error = null
        }
        if ((handsFree || recording != null) && !hasMicPermission()) microphoneFailed()
    }

    override fun onPause() {
        resumed = false
        Shift.resumed = false
        Shift.acknowledged = null
        stopAudio()
        Shift.render?.invoke()
        super.onPause()
    }

    private fun acknowledge(snapshot: Room) {
        if (!resumed || room?.phase != "ringing" || snapshot.alertKey != room?.alertKey) return
        syncAudio()
        Shift.acknowledged = snapshot.alertKey
        Shift.render?.invoke()
        if (Shift.policy.claimSound(snapshot.alertKey)) runCatching { voice.ring() }
    }

    private suspend fun handleAction(action: AlertAction) {
        val api = client ?: return
        if (Shift.api !== api) return
        try {
            val fresh = withContext(Dispatchers.IO) { api.state() }
            if (client !== api || Shift.api !== api || !resumed || busy || Shift.action != action) return
            Shift.publish(api, fresh)
            val current = room
            if (current == null || !action.matches(fresh) || !action.matches(current)) {
                Shift.action = null
                error = "That alert is no longer current."
                return
            }
            val unlocked = getSystemService(android.app.KeyguardManager::class.java)?.isDeviceLocked == false
            if (!unlocked) {
                error = "Unlock to respond from Nightshift."
                return
            }
            Shift.action = null
            send(current, action.kind)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (client === api && !api.isExpired && Shift.action == action) {
                Shift.action = null
                error = "Could not verify the latest incident. Reconnect to continue."
            }
        }
    }

    private fun openFullScreenSettings() {
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:$packageName")))
            } catch (_: RuntimeException) {
                error = "Open Android settings to allow full-screen notifications for Nightshift."
            }
        }
    }

    private fun toggleAlerts() {
        if (Shift.api != null) disableAlerts()
        else if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(POST_NOTIFICATIONS) != PERMISSION_GRANTED)
            notifications.launch(POST_NOTIFICATIONS)
        else enableAlerts()
    }

    private fun enableAlerts() {
        val api = client ?: return
        if (!visible || Shift.api != null) return
        channelWarning = notices.channelWarning()
        if (!notices.available()) {
            error = channelWarning
            return
        }
        error = null
        Shift.latest = room
        Shift.api = api
        try {
            startForegroundService(Intent(this, AlertService::class.java))
        } catch (_: RuntimeException) {
            Shift.end()
            error = "Android could not start background alerts."
        }
    }

    private fun disableAlerts() {
        Shift.end()
        stopService(Intent(this, AlertService::class.java))
    }

    private suspend fun refresh(api: Controller) {
        val before = room
        try {
            val next = withContext(Dispatchers.IO) { api.state() }
            if (client === api && (next.snapshotSeq > 0 || (room === before && !busy))) Shift.publish(api, next)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (client === api && !api.isExpired && room === before && !busy && !Shift.connected) {
                session.offline = true
                stopAudio()
                if (room == null) {
                    disconnect()
                    error = "Could not verify the latest incident. Reconnect to continue."
                }
            }
        }
    }

    private fun send(snapshot: Room, kind: String, value: String = "", onDone: (Boolean) -> Unit = {}) {
        if (kind == "hangup" || kind == "reset") disableHandsFree()
        request(snapshot, speak = snapshot.phase == "active" || kind == "answer" || handsFree,
            onDone = { onDone(it == null) }) { api ->
            PromptResult("", api.event(snapshot, kind, value))
        }
    }

    private fun request(
        snapshot: Room,
        speak: Boolean = false,
        onDone: (String?) -> Unit = {},
        operation: suspend (Controller) -> PromptResult,
    ) {
        val api = client
        if (api == null || api.isExpired || busy || offline || recording != null || snapshot.revision != room?.revision) {
            return onDone("State changed. Review the latest update.")
        }
        busy = true
        pauseListening()
        stopSpeaking(resumeListening = false)
        voice.silence()
        error = null
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { operation(api) }
                if (client !== api || api.isExpired) return@launch
                val next = result.snapshot
                Shift.publish(api, next)
                // Retire the previous phase's audio before starting the new reply.
                syncAudio()
                val current = room
                if (speak && current != null && current.phase != "ringing" && current.phase == next.phase &&
                    current.incidentId == next.incidentId && current.pending?.id == next.pending?.id) {
                    val line = next.transcript.lastOrNull { it.speaker == "Nightshift" }
                    val id = result.id ?: line?.takeIf { it !in snapshot.transcript }?.id
                    if (id != null && (current.transcript.lastOrNull()?.id == id || current.briefing?.id == id ||
                            current === next)) play(id)
                }
                onDone(null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (client !== api || api.isExpired) return@launch
                val message = if (e is MonitorRejected) {
                    if (e.code == 403 && !e.detail.contains("403")) "HTTP 403: ${e.detail}" else e.detail
                } else when (e.message) {
                    "HTTP 403" -> "HTTP 403: Request rejected by controller."
                    "HTTP 409" -> "State changed. Review the latest update."
                    "HTTP 422" -> "Check the request and try again."
                    "HTTP 404", "HTTP 405" -> "This controller doesn’t support that request."
                    else -> "Request failed. Check your connection and try again."
                }
                error = message
                onDone(message)
            } finally {
                busy = false
                listen()
            }
        }
    }

    private fun canRecordAgainst(snapshot: Room, current: Room?): Boolean =
        current != null && current.serverEpoch == snapshot.serverEpoch &&
            current.supportsVoice && current.phase == snapshot.phase &&
            current.incidentId == snapshot.incidentId && current.pending?.id == snapshot.pending?.id &&
            (current.revision == snapshot.revision ||
                (snapshot.phase == "standby" && snapshot.pending == null && snapshot.monitor))

    private fun hasMicPermission() = checkSelfPermission(RECORD_AUDIO) == PERMISSION_GRANTED

    private fun mic(snapshot: Room, continuous: Boolean = false) {
        if (recording != null) return
        if (!resumed || busy || offline || !snapshot.supportsVoice || !canRecordAgainst(snapshot, room)) return
        if (hasMicPermission()) startRecording(snapshot, continuous)
        else {
            permissionRoom = snapshot
            requestHandsFree = continuous
            permission.launch(RECORD_AUDIO)
        }
    }

    private fun startRecording(snapshot: Room, continuous: Boolean) {
        error = null
        permissionDenied = false
        if (continuous) {
            stopSpeaking(resumeListening = false)
            handsFree = true
            listen()
            return
        }
        stopAudio()
        recording = snapshot
        startingRecording = true
        pendingStop = null
        singleShot = lifecycleScope.launch {
            var started = false
            try {
                HandsFreeRecorder.microphone.withLock {
                    ensureActive()
                    voice.start({ finishRecording(hold = true) }, ::microphoneFailed)
                    started = true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                microphoneFailed()
            } finally {
                startingRecording = false
            }
            if (started) pendingStop?.let { hold ->
                pendingStop = null
                singleShot = null
                finishRecording(hold)
            }
        }
    }

    private fun microphoneFailed() {
        stopAudio()
        error = if (hasMicPermission()) "Microphone unavailable. Type your reply instead."
            else "Microphone permission denied. Type your reply instead."
    }

    private fun finishRecording(hold: Boolean = false) {
        val snapshot = recording ?: return
        heldClip?.let { bytes ->
            if (hold) return
            heldClip = null
            recording = null
            submitClip(snapshot, bytes, wav = false)
            return
        }
        if (startingRecording) {
            pendingStop = hold
            return
        }
        if (singleShot?.isActive == true) return
        pendingStop = null
        singleShot = lifecycleScope.launch {
            val bytes = try {
                voice.finish()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (hold && bytes != null && bytes.isNotEmpty()) {
                heldClip = bytes
                return@launch
            }
            recording = null
            if (bytes == null || bytes.isEmpty()) error = "No audio captured. Try speaking longer."
            else submitClip(snapshot, bytes, wav = false)
        }
    }

    private fun submitClip(snapshot: Room, bytes: ByteArray, wav: Boolean) {
        val current = room ?: return
        if (!hasMicPermission()) return microphoneFailed()
        if (!canRecordAgainst(snapshot, current)) {
            error = "Incident changed. Recording discarded."
            return
        }
        val generation = voiceGeneration
        request(current, speak = true) { api ->
            withContext(Dispatchers.Main.immediate) { transcribing = true }
            val text = try {
                api.transcribe(bytes, wav).trim()
            } finally {
                withContext(NonCancellable + Dispatchers.Main.immediate) { transcribing = false }
            }
            val latest = withContext(Dispatchers.Main.immediate) {
                if (!visible || generation != voiceGeneration || client !== api || !hasMicPermission() ||
                    (wav && !handsFree)) {
                    throw CancellationException("Recording discarded")
                }
                val fresh = room
                if (!canRecordAgainst(snapshot, fresh)) {
                    error = "Incident changed. Recording discarded."
                    throw CancellationException("Incident changed")
                }
                checkNotNull(fresh)
            }
            if (text.isBlank()) throw MonitorRejected("No speech detected. Try speaking again.")
            val pendingKind = if (latest.pending != null) pendingReplyKind(text) else null
            when {
                pendingKind != null -> PromptResult("", api.event(latest, pendingKind))
                latest.monitor && latest.phase != "active" -> api.promptMonitor(latest, text)
                else -> PromptResult("", api.event(latest, "say", text))
            }
        }
    }

    private fun canListen(): Boolean = handsFree && !busy && visible && !offline && room?.supportsVoice == true &&
        recording == null && !((room?.pending != null || replaying) && audioLine != null)

    private fun listen() {
        if (!canListen() || listener?.isActive == true) return
        listener = lifecycleScope.launch {
            try {
                // Let the last speaker samples drain before listening for an approval.
                if (room?.pending != null) delay(350)
                if (!canListen()) return@launch
                var start: Room? = null
                val bytes = recorder.capture { detected ->
                    if (!canListen()) throw CancellationException()
                    hearing = detected
                    start = if (detected) room else null
                    if (detected) stopSpeaking(resumeListening = false)
                }
                hearing = false
                listener = null
                if (canListen()) start?.let { submitClip(it, bytes, wav = true) }
                listen()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                microphoneFailed()
            }
        }
    }

    private fun pauseListening() {
        listener?.cancel()
        listener = null
        hearing = false
    }

    private fun disableHandsFree() {
        handsFree = false
        voiceGeneration++
        pauseListening()
    }

    private fun play(id: String, explicit: Boolean = false) {
        val api = client ?: return
        if (!resumed || (!explicit && session.muted) || room?.live != true || recording != null) return
        if (explicit) {
            error = null
            pauseListening()
        } else if (hearing) return
        stopSpeaking(resumeListening = false)
        if (room?.pending != null) pauseListening()
        replaying = explicit
        audioLine = id
        preparing = true
        playback = lifecycleScope.launch {
            val failed = {
                preparing = false
                audioLine = null
                error = "Couldn’t play this reply. Tap Listen to retry."
                listen()
            }
            try {
                val bytes = api.speech(id)
                if (client !== api || api.isExpired || !resumed) {
                    audioLine = null
                    preparing = false
                    return@launch
                }
                voice.play(bytes, onStart = {
                    preparing = false
                    if (room?.pending != null) pauseListening()
                }, onStop = {
                    preparing = false
                    audioLine = null
                    if (!suppressListen) listen()
                }, onError = failed)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (client === api && !api.isExpired) failed() else {
                    audioLine = null
                    preparing = false
                }
            }
        }
    }

    private fun stopSpeaking(resumeListening: Boolean = true) {
        val prevSuppress = suppressListen
        if (!resumeListening) suppressListen = true
        try {
            playback?.cancel()
            playback = null
            voice.stopPlayback()
            preparing = false
            audioLine = null
        } finally {
            suppressListen = prevSuppress
        }
        if (resumeListening) listen()
    }

    private fun stopAudio() {
        heldClip = null
        disableHandsFree()
        startingRecording = false
        pendingStop = null
        singleShot?.cancel()
        singleShot = null
        stopSpeaking(resumeListening = false)
        recording = null
        voice.cancel()
        voice.silence()
    }

    override fun onStop() {
        permissionRoom = null
        stopAudio()
        super.onStop()
    }

    private fun disconnect() {
        permissionDenied = false
        permissionRoom = null
        stopAudio()
        if (Shift.api != null) disableAlerts()
        session.disconnect()
    }

    override fun onDestroy() {
        stopAudio()
        voice.close()
        super.onDestroy()
    }
}
