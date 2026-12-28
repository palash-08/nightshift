package pro.palash.nightshift

import android.Manifest.permission.RECORD_AUDIO
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

private const val RATE = 16_000
private const val FRAME = RATE / 50 // 20 ms
private const val PRE_ROLL = 10
private const val MAX_SAMPLES = RATE * 15

private const val WARMUP_FRAMES = 20 // ~400 ms initial noise calibration

// Fixed-size buffers. Only assemble a WAV when a valid utterance ends.
internal class SpeechDetector(private val minVoicedMs: Int = 250) {
    private val history = ShortArray(PRE_ROLL * FRAME)
    private val clip = ShortArray(MAX_SAMPLES)
    private var cursor = 0
    private var filled = 0
    private var size = 0
    private var noise = 100.0
    private var framesSeen = 0
    private var consecutive = 0
    private var voiced = 0
    private var quiet = 0
    val hearing get() = size > 0

    fun accept(frame: ShortArray): ByteArray? {
        var energy = 0L
        for (sample in frame) energy += sample.toLong() * sample
        val rms = sqrt(energy.toDouble() / FRAME)
        val warmingUp = framesSeen < WARMUP_FRAMES
        if (warmingUp) framesSeen++
        val speech = !warmingUp && rms >= if (hearing) maxOf(180.0, noise * 1.8) else maxOf(280.0, noise * 3)
        if (!hearing) {
            frame.copyInto(history, cursor)
            cursor = (cursor + FRAME) % history.size
            filled = minOf(filled + FRAME, history.size)
            if (!speech) {
                consecutive = 0
                val rate = when {
                    warmingUp -> if (rms < noise) 0.25 else 0.35
                    rms < noise -> 0.12
                    else -> 0.04
                }
                noise += (rms - noise) * rate
                return null
            }
            if (++consecutive < 3) return null
            // Include consonants just before the trigger and the three trigger frames.
            if (filled == history.size) history.copyInto(clip, 0, cursor)
            history.copyInto(clip, filled - cursor, 0, cursor)
            size = filled
            voiced = consecutive
            return null
        }
        frame.copyInto(clip, size)
        size += FRAME
        if (speech) {
            voiced++
            quiet = 0
        } else quiet++
        if (quiet < 35 && size < MAX_SAMPLES) return null
        val result = if (voiced * FRAME >= RATE * minVoicedMs / 1000) wav(clip, size) else null
        size = 0
        voiced = 0
        consecutive = 0
        quiet = 0
        cursor = 0
        filled = 0
        return result
    }

    private fun wav(samples: ShortArray, count: Int): ByteArray {
        val bytes = count * 2
        val out = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN)
        out.put("RIFF".toByteArray()).putInt(36 + bytes).put("WAVEfmt ".toByteArray())
        out.putInt(16).putShort(1).putShort(1).putInt(RATE).putInt(RATE * 2)
        out.putShort(2).putShort(16).put("data".toByteArray()).putInt(bytes)
        out.asShortBuffer().put(samples, 0, count)
        return out.array()
    }
}

internal class HandsFreeRecorder(context: Context) {
    private val app = context.applicationContext

    private fun checkPermission() {
        if (app.checkSelfPermission(RECORD_AUDIO) != PERMISSION_GRANTED) throw SecurityException()
    }

    @SuppressLint("MissingPermission")
    private fun open(): AudioRecord {
        checkPermission()
        val mono = AudioFormat.CHANNEL_IN_MONO
        val pcm = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioRecord.getMinBufferSize(RATE, mono, pcm)
        check(minimum > 0)
        for (source in listOf(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
        )) {
            val audio = try {
                AudioRecord(source, RATE, mono, pcm, maxOf(minimum, FRAME * 16))
            } catch (_: IllegalArgumentException) {
                continue
            }
            try {
                if (audio.state == AudioRecord.STATE_INITIALIZED) {
                    audio.startRecording()
                    if (audio.recordingState == AudioRecord.RECORDSTATE_RECORDING) return audio
                }
            } catch (_: IllegalStateException) {
                // Some devices advertise voice recognition but only support MIC.
            } catch (e: SecurityException) {
                audio.release()
                throw e
            }
            audio.release()
        }
        error("Microphone unavailable")
    }

    suspend fun capture(pending: Boolean = false, onHearing: (Boolean) -> Unit): ByteArray = withContext(Dispatchers.IO) {
        microphone.withLock {
            val audioManager = app.getSystemService(AudioManager::class.java)
            var savedMode: Int? = null
            var audio: AudioRecord? = null
            var echo: AcousticEchoCanceler? = null
            try {
                if (audioManager != null) {
                    val currentMode = runCatching { audioManager.mode }.getOrNull()
                    if (currentMode != null && currentMode != AudioManager.MODE_IN_COMMUNICATION) {
                        savedMode = currentMode
                        runCatching { audioManager.mode = AudioManager.MODE_IN_COMMUNICATION }
                    }
                }
                val record = open()
                audio = record
                if (AcousticEchoCanceler.isAvailable()) {
                    echo = runCatching { AcousticEchoCanceler.create(record.audioSessionId) }.getOrNull()
                    runCatching { echo?.enabled = true }
                }
                val detector = SpeechDetector(minVoicedMs = if (pending) 160 else 250)
                val frame = ShortArray(FRAME)
                var offset = 0
                var emptyReads = 0
                var frames = 0
                var result: ByteArray? = null
                while (result == null) {
                    ensureActive()
                    if (frames % 10 == 0 && offset == 0 && emptyReads == 0) checkPermission()
                    // Never block cancellation on a wedged audio driver.
                    val count = record.read(frame, offset, FRAME - offset, AudioRecord.READ_NON_BLOCKING)
                    check(count >= 0)
                    if (count == 0) {
                        check(++emptyReads < 800)
                        delay(8)
                        continue
                    }
                    emptyReads = 0
                    offset += count
                    if (offset == FRAME) {
                        frames++
                        offset = 0
                        val wasHearing = detector.hearing
                        result = detector.accept(frame)
                        if (result == null && wasHearing != detector.hearing) {
                            withContext(Dispatchers.Main.immediate) { onHearing(detector.hearing) }
                        }
                    }
                }
                result
            } finally {
                runCatching { echo?.release() }
                audio?.let {
                    runCatching { it.stop() }
                    it.release()
                }
                savedMode?.let { mode -> runCatching { audioManager?.mode = mode } }
            }
        }
    }

    companion object {
        // Serialize teardown, re-enabling and handover to the single-shot recorder.
        val microphone = Mutex()
    }
}
