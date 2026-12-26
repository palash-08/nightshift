package pro.palash.nightshift

import android.Manifest.permission.RECORD_AUDIO
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.os.Bundle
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
    private val visible get() = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val current = room
            if (current == null) {
                ConnectScreen(getPreferences(MODE_PRIVATE).getString("origin", "").orEmpty(),
                    busy, error, ::connect)
            } else {
                IncidentScreen(current, busy, offline, if (offline) "Connection lost. Reconnecting…" else error,
                    recording != null, { kind, value -> send(current, kind, value) },
                    { mic(current) }, ::stopAudio, ::play, ::disconnect)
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

    private fun connect(url: String, password: String) {
        if (busy) return
        val api = try {
            Controller(url.trim(), password)
        } catch (_: IllegalArgumentException) {
            error = "Enter the controller HTTPS origin without a path."
            return
        }
        client = api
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
        stopAudio()
        super.onStop()
    }

    private fun disconnect() {
        stopAudio()
        client?.close()
        client = null
        room = null
        offline = false
        error = null
    }

    override fun onDestroy() {
        disconnect()
        super.onDestroy()
    }
}
