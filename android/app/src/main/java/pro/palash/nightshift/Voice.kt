package pro.palash.nightshift

import android.content.Context
import android.media.*
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.*
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal const val CLIP_SECONDS = 20

class Voice(context: Context) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val cache = app.cacheDir
    private val audio = app.getSystemService(AudioManager::class.java)
    private val mediaAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private val commAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private var handsFreeMode = false
    private var previousAudioMode: Int? = null
    private var previousSpeakerphone: Boolean? = null
    private var focus: AudioFocusRequest? = null
    private var recorder: MediaRecorder? = null
    private var recordFile: File? = null
    private var limitTask: Runnable? = null
    private var player: MediaPlayer? = null
    private var playFile: File? = null
    private var onStopped: (() -> Unit)? = null
    private var ringtone: Ringtone? = null

    init { cleanCache() }

    // A previous Activity can still be cleaning up when its replacement starts.
    private fun cleanCache() {
        val dir = cache
        io.launch {
            dir.listFiles()?.forEach { file ->
                if (file.name.startsWith("voice-") && file.extension in setOf("m4a", "wav") &&
                    file !in activeFiles && file.isFile) file.delete()
            }
        }
    }

    private fun temp(extension: String) = File(cache, "voice-${UUID.randomUUID()}.$extension")
        .also { activeFiles.add(it) }

    private fun discard(file: File) {
        io.launch {
            activeFiles.remove(file)
            file.delete()
        }
    }

    fun start(onLimit: () -> Unit, onError: () -> Unit) {
        cancel()
        val rec = newRecorder()
        val file = temp("m4a")
        try {
            rec.setOnErrorListener { failed, _, _ ->
                if (failed === recorder) {
                    cancel()
                    onError()
                }
            }
            rec.setAudioSource(MediaRecorder.AudioSource.MIC)
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            rec.setAudioChannels(1)
            rec.setAudioSamplingRate(16_000)
            rec.setAudioEncodingBitRate(64_000)
            rec.setOutputFile(file)
            rec.prepare()
            rec.start()
        } catch (e: Exception) {
            runCatching { rec.release() }
            discard(file)
            throw e
        }
        recorder = rec
        recordFile = file
        limitTask = Runnable { onLimit() }.also { main.postDelayed(it, CLIP_SECONDS * 1000L) }
    }

    suspend fun finish(): ByteArray {
        val file = checkNotNull(recordFile)
        recordFile = null
        return try {
            if (stopRecorder()) withContext(Dispatchers.IO) { file.readBytes() } else ByteArray(0)
        } finally {
            discard(file)
        }
    }

    fun cancel() {
        stopRecorder()
        recordFile?.let(::discard)
        recordFile = null
    }

    fun setHandsFreeMode(enabled: Boolean) {
        if (enabled == handsFreeMode) return
        handsFreeMode = enabled
        val am = audio ?: return
        if (enabled) {
            previousAudioMode = runCatching { am.mode }.getOrNull()
            runCatching { am.mode = AudioManager.MODE_IN_COMMUNICATION }
            if (Build.VERSION.SDK_INT >= 31) {
                val devices = runCatching { am.availableCommunicationDevices }.getOrDefault(emptyList())
                val preferred = devices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_HEARING_AID
                } ?: devices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_USB_HEADSET
                } ?: devices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                }
                if (preferred != null) {
                    runCatching { am.setCommunicationDevice(preferred) }
                }
            } else {
                val outputs = runCatching { am.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrDefault(emptyArray())
                val hasHeadset = outputs.any { dev ->
                    dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                        dev.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        dev.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                        dev.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                        (Build.VERSION.SDK_INT >= 28 && dev.type == AudioDeviceInfo.TYPE_HEARING_AID)
                }
                if (!hasHeadset) {
                    @Suppress("DEPRECATION")
                    runCatching {
                        previousSpeakerphone = am.isSpeakerphoneOn
                        am.isSpeakerphoneOn = true
                    }
                }
            }
        } else {
            if (Build.VERSION.SDK_INT >= 31) {
                runCatching { am.clearCommunicationDevice() }
            } else {
                previousSpeakerphone?.let { prev ->
                    @Suppress("DEPRECATION")
                    runCatching { am.isSpeakerphoneOn = prev }
                }
                previousSpeakerphone = null
            }
            previousAudioMode?.let { prev ->
                runCatching { am.mode = prev }
            }
            previousAudioMode = null
        }
    }

    suspend fun play(
        wav: ByteArray,
        communication: Boolean = handsFreeMode,
        onStart: () -> Unit,
        onStop: () -> Unit,
        onError: (String?) -> Unit,
    ) {
        stopPlayback()
        val file = temp("wav")
        var handedOff = false
        try {
            withContext(Dispatchers.IO) { file.writeBytes(wav) }
            val mp = MediaPlayer()
            val attrs = if (communication || handsFreeMode) commAttributes else mediaAttributes
            player = mp
            playFile = file
            onStopped = onStop
            fun failed(message: String? = null) {
                if (player !== mp) return
                onStopped = null
                stopPlayback()
                onError(message)
            }
            try {
                mp.setAudioAttributes(attrs)
                mp.setOnPreparedListener {
                    if (player !== mp) return@setOnPreparedListener
                    try {
                        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                            .setAudioAttributes(attrs)
                            .setOnAudioFocusChangeListener({ change ->
                                if (player === mp &&
                                    (change == AudioManager.AUDIOFOCUS_LOSS ||
                                        change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
                                ) {
                                    stopPlayback()
                                }
                            }, main)
                            .build()
                        if (audio?.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                            failed("Audio focus denied. Pause other audio apps and tap Listen.")
                            return@setOnPreparedListener
                        }
                        focus = request
                        mp.start()
                        onStart()
                    } catch (_: RuntimeException) {
                        failed()
                    }
                }
                mp.setOnCompletionListener { if (player === mp) stopPlayback() }
                mp.setOnErrorListener { _, _, _ -> failed(); true }
                // Keep the file alive until stopPlayback() runs after async preparation/playback.
                mp.setDataSource(file.absolutePath)
                mp.prepareAsync()
                handedOff = true
            } catch (e: Exception) {
                onStopped = null
                stopPlayback()
                throw e
            }
        } finally {
            if (!handedOff) discard(file)
        }
    }

    fun ring() {
        if (ringtone?.isPlaying == true) return
        val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE) ?: return
        val tone = RingtoneManager.getRingtone(app, uri) ?: return
        if (Build.VERSION.SDK_INT >= 28) {
            tone.isLooping = true
            tone.audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
        }
        tone.play()
        ringtone = tone
    }

    fun stopRingtone() {
        runCatching { ringtone?.stop() }
        ringtone = null
    }

    fun silence() {
        stopPlayback()
        stopRingtone()
    }

    fun close() {
        cancel()
        silence()
        setHandsFreeMode(false)
        main.removeCallbacksAndMessages(null)
        cleanCache()
    }

    private fun stopRecorder(): Boolean {
        limitTask?.let { main.removeCallbacks(it) }
        limitTask = null
        val rec = recorder ?: return false
        recorder = null
        return try {
            rec.stop()
            true
        } catch (_: RuntimeException) {
            false
        } finally {
            runCatching { rec.release() }
        }
    }

    fun playbackPosition(): Pair<Int, Int>? {
        val active = player ?: return null
        return runCatching { active.currentPosition to active.duration }.getOrNull()
    }

    fun stopPlayback() {
        val mp = player
        player = null
        val file = playFile
        playFile = null
        runCatching { mp?.release() }
        file?.let(::discard)
        focus?.let { runCatching { audio?.abandonAudioFocusRequest(it) } }
        focus = null
        val stopped = onStopped
        onStopped = null
        stopped?.invoke()
    }

    private fun newRecorder(): MediaRecorder =
        if (Build.VERSION.SDK_INT >= 31) MediaRecorder(app)
        else @Suppress("DEPRECATION") MediaRecorder()

    private companion object {
        val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val activeFiles = ConcurrentHashMap.newKeySet<File>()
    }
}
