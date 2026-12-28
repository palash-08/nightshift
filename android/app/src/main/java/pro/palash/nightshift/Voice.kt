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
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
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

    suspend fun play(wav: ByteArray, onStart: () -> Unit, onStop: () -> Unit, onError: () -> Unit) {
        stopPlayback()
        val file = temp("wav")
        var handedOff = false
        try {
            withContext(Dispatchers.IO) { file.writeBytes(wav) }
            val mp = MediaPlayer()
            player = mp
            playFile = file
            onStopped = onStop
            fun failed() {
                if (player !== mp) return
                stopPlayback()
                onError()
            }
            try {
                mp.setAudioAttributes(attributes)
                mp.setOnPreparedListener {
                    if (player !== mp) return@setOnPreparedListener
                    try {
                        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                            .setAudioAttributes(attributes)
                            .setOnAudioFocusChangeListener({ change ->
                                if (player === mp && change < 0) stopPlayback()
                            }, main)
                            .build()
                        if (audio?.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                            failed()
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
