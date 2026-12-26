package pro.palash.nightshift

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.io.File
import java.util.UUID

internal const val CLIP_SECONDS = 20

class Voice(context: Context) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val cache = app.cacheDir

    private var recorder: MediaRecorder? = null
    private var recordFile: File? = null
    private var limitTask: Runnable? = null

    private var player: MediaPlayer? = null
    private var playFile: File? = null
    private var playError: (() -> Unit)? = null

    private var ringtone: Ringtone? = null

    fun start(onLimit: () -> Unit) {
        cancel()
        val file = File(cache, "voice-rec-${UUID.randomUUID()}.m4a")
        val rec = newRecorder()
        try {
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
            rec.release()
            file.delete()
            throw e
        }
        recorder = rec
        recordFile = file
        val task = Runnable { onLimit() }
        limitTask = task
        main.postDelayed(task, CLIP_SECONDS * 1000L)
    }

    fun finish(): ByteArray {
        val file = checkNotNull(recordFile) { "not recording" }
        return try {
            if (stopRecorder()) file.readBytes() else ByteArray(0)
        } finally {
            file.delete()
            recordFile = null
        }
    }

    fun cancel() {
        stopRecorder()
        recordFile?.delete()
        recordFile = null
    }

    fun play(wav: ByteArray, onError: () -> Unit) {
        stopPlayback()
        val file = File(cache, "voice-play-${UUID.randomUUID()}.wav")
        file.writeBytes(wav)
        playFile = file
        playError = onError
        val mp = MediaPlayer()
        player = mp
        mp.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
        mp.setOnPreparedListener { prepared ->
            if (player === prepared) prepared.start()
        }
        mp.setOnCompletionListener { done ->
            if (player === done) stopPlayback()
        }
        mp.setOnErrorListener { failed, _, _ ->
            if (player === failed) {
                val err = playError
                stopPlayback()
                if (err != null) main.post(err)
            }
            true
        }
        try {
            mp.setDataSource(file.absolutePath)
            mp.prepareAsync()
        } catch (e: Exception) {
            stopPlayback()
            throw e
        }
    }

    fun ring() {
        if (ringtone?.isPlaying == true) return
        val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE) ?: return
        val tone = RingtoneManager.getRingtone(app, uri) ?: return
        if (Build.VERSION.SDK_INT >= 28) {
            tone.isLooping = true
            tone.audioAttributes =
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
        }
        tone.play()
        ringtone = tone
    }

    fun silence() {
        stopPlayback()
        ringtone?.stop()
        ringtone = null
    }

    fun close() {
        cancel()
        silence()
        main.removeCallbacksAndMessages(null)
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
            rec.release()
        }
    }

    private fun stopPlayback() {
        playError = null
        val mp = player
        player = null
        if (mp != null) {
            try {
                mp.stop()
            } catch (_: IllegalStateException) {
            }
            mp.reset()
            mp.release()
        }
        playFile?.delete()
        playFile = null
    }

    private fun newRecorder(): MediaRecorder =
        if (Build.VERSION.SDK_INT >= 31) {
            MediaRecorder(app)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }
}
