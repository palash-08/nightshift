package pro.palash.nightshift

import android.Manifest.permission.RECORD_AUDIO
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.os.Bundle
import android.os.Build
import android.content.Intent
import android.Manifest.permission.POST_NOTIFICATIONS
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.*

class MainActivity : ComponentActivity() {
    private val voice by lazy { Voice(this) }
    private var client: Controller? = null
    private var room by mutableStateOf<Room?>(null)
    private var busy by mutableStateOf(false)
    private var error by mutableStateOf<String?>(null)
    private var promptReply by mutableStateOf<String?>(null)
    private var offline by mutableStateOf(false)
    private var recording by mutableStateOf<Room?>(null)
    private var playback: Job? = null
    private var permissionRoom: Room? = null
    private val permission = registerForActivityResult(RequestPermission()) { granted ->
        val requested = permissionRoom
        permissionRoom = null
        if (!granted) error = "Microphone permission denied. Type your reply instead."
        else if (requested != null && requested == room && visible && !offline && !busy)
            startRecording(requested)
    }
    private val notifications = registerForActivityResult(RequestPermission()) { granted ->
        if (granted) enableAlerts() else error = "Allow notifications to receive background alerts."
    }
    private val visible get() = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        client = Shift.api
        Shift.activityClient = client
        busy = client != null
        setContent {
            val current = room
            if (current == null) {
                ConnectScreen(getPreferences(MODE_PRIVATE).getString("origin", "").orEmpty(),
                    busy, error, ::connect)
            } else {
                IncidentScreen(current, busy, offline, if (offline) "Connection lost. Reconnecting…" else error,
                    recording != null, { kind, value -> send(current, kind, value) },
                    { mic(current) }, ::stopAudio, ::play, ::disconnect,
                    Shift.api != null, Shift.connected, ::toggleAlerts,
                    promptReply,
                    { text -> runMonitorPrompt(current, text) },
                    { id, action -> runMonitorAction(current, id, action) })
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    val api = client
                    if (api != null && !busy) refresh(api)
                    delay(2000)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        Shift.visible = true
        AlertNotifications(this).clear()
    }

    override fun onResume() {
        super.onResume()
        val api = client ?: return
        val action = Shift.action
        Shift.action = null
        if (room != null && (action == null || busy)) return
        if (Shift.api !== api) {
            if (room == null) {
                busy = false
                disconnect()
            }
            return
        }
        busy = true
        lifecycleScope.launch {
            try {
                val fresh = withContext(Dispatchers.IO) { api.state() }
                update(fresh)
                busy = false
                if (action != null && visible && Shift.api === api) {
                    val unlocked = getSystemService(android.app.KeyguardManager::class.java)?.isDeviceLocked == false
                    if (!unlocked) error = "Unlock to respond from Nightshift."
                    else if (action.matches(fresh)) send(fresh, action.kind)
                    else error = "That alert is no longer current."
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                busy = false
                if (room == null) disconnect()
                error = "Could not verify the latest incident. Reconnect to continue."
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
        if (!AlertNotifications(this).available()) {
            error = "Enable both Nightshift notification channels in Android settings."
            return
        }
        error = null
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

    private fun connect(url: String, password: String) {
        if (busy) return
        val api = try {
            Controller(url.trim(), password)
        } catch (_: IllegalArgumentException) {
            error = "Enter the controller HTTPS origin without a path."
            return
        }
        client = api
        Shift.activityClient = api
        busy = true
        error = null
        lifecycleScope.launch {
            try {
                val state = withContext(Dispatchers.IO) { api.state() }
                getPreferences(MODE_PRIVATE).edit().putString("origin", url.trim()).apply()
                update(state)
            } catch (e: Exception) {
                disconnect()
                error = if (e.message == "HTTP 401") "Check your operator password."
                    else "Could not connect. Check the address and private network."
            } finally {
                busy = false
            }
        }
    }

    private suspend fun refresh(api: Controller) {
        val before = room
        try {
            val next = withContext(Dispatchers.IO) { api.state() }
            // A local event may have finished while the earlier read was in flight.
            if (client === api && room === before && !busy) update(next)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (client === api && room === before && !busy) {
                offline = true
                stopAudio()
            }
        }
    }

    private fun update(next: Room) {
        offline = false
        if (recording?.let { it.revision != next.revision } == true) {
            error = "Incident changed. Recording discarded."
            stopAudio()
        } else if (room?.phase != next.phase) stopAudio()
        room = next
        if (visible && next.phase == "ringing") runCatching { voice.ring() }
    }

    private fun send(snapshot: Room, kind: String, value: String = "", clip: ByteArray? = null) {
        val api = client ?: return
        if (busy || offline || snapshot.revision != room?.revision) return
        stopAudio()
        busy = true
        error = null
        lifecycleScope.launch {
            try {
                val next = withContext(Dispatchers.IO) {
                    val text = clip?.let { api.transcribe(it) } ?: value
                    // Preserve the original revision and approval ID through transcription.
                    api.event(snapshot, kind, text)
                }
                update(next)
                val line = next.transcript.lastOrNull()
                if (line?.speaker == "Nightshift" && line.id != snapshot.transcript.lastOrNull()?.id)
                    play(line.id)
            } catch (e: Exception) {
                error = when (e.message) {
                    "HTTP 409" -> "Incident changed. Review the latest state."
                    else -> "Request failed. Check the incident before trying again."
                }
            } finally {
                busy = false
            }
        }
    }

    private fun runMonitorPrompt(snapshot: Room, text: String) {
        val api = client ?: return
        if (busy || offline || snapshot.revision != room?.revision) return
        busy = true
        error = null
        lifecycleScope.launch {
            try {
                val res = withContext(Dispatchers.IO) { api.promptMonitor(snapshot, text) }
                promptReply = res.reply.takeIf { it.isNotBlank() }
                update(res.snapshot)
            } catch (e: Exception) {
                error = if (e.message == "HTTP 409") "State changed. Check the latest update."
                else "Monitor request failed. Try again."
            } finally {
                busy = false
            }
        }
    }

    private fun runMonitorAction(snapshot: Room, id: String, action: String) {
        val api = client ?: return
        if (busy || offline || snapshot.revision != room?.revision) return
        busy = true
        error = null
        lifecycleScope.launch {
            try {
                val res = withContext(Dispatchers.IO) { api.monitorAction(snapshot, id, action) }
                promptReply = res.reply.takeIf { it.isNotBlank() }
                update(res.snapshot)
            } catch (e: Exception) {
                error = if (e.message == "HTTP 409") "State changed. Check the latest update."
                else "Monitor action failed."
            } finally {
                busy = false
            }
        }
    }

    private fun mic(snapshot: Room) {
        if (recording != null) return finishRecording()
        if (busy || offline || !snapshot.live || snapshot.phase != "active") return
        if (checkSelfPermission(RECORD_AUDIO) == PERMISSION_GRANTED) startRecording(snapshot)
        else {
            permissionRoom = snapshot
            permission.launch(RECORD_AUDIO)
        }
    }

    private fun startRecording(snapshot: Room) {
        stopAudio()
        error = null
        try {
            voice.start(::finishRecording)
            recording = snapshot
        } catch (_: Exception) {
            error = "Microphone unavailable. Type your reply instead."
        }
    }

    private fun finishRecording() {
        val snapshot = recording ?: return
        recording = null
        val bytes = runCatching { voice.finish() }.getOrNull()
        if (bytes == null || bytes.isEmpty()) error = "No audio captured. Try speaking longer."
        else send(snapshot, "say", clip = bytes)
    }

    private fun play(id: String) {
        val api = client ?: return
        if (!visible || room?.live != true || recording != null) return
        stopAudio()
        playback = lifecycleScope.launch {
            val failed = { error = "Audio unavailable. Read the transcript below." }
            try {
                val bytes = withContext(Dispatchers.IO) { api.speech(id) }
                voice.play(bytes, failed)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed()
            }
        }
    }

    private fun stopAudio() {
        permissionRoom = null
        playback?.cancel()
        recording = null
        voice.close()
    }

    override fun onStop() {
        Shift.visible = false
        stopAudio()
        super.onStop()
    }

    private fun disconnect() {
        stopAudio()
        if (Shift.api != null) disableAlerts()
        Shift.activityClient = null
        client?.close()
        client = null
        room = null
        offline = false
        error = null
        promptReply = null
    }

    override fun onDestroy() {
        stopAudio()
        if (Shift.activityClient === client) Shift.activityClient = null
        if (Shift.api !== client) client?.close()
        super.onDestroy()
    }
}
