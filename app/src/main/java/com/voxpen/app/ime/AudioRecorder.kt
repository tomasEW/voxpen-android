package com.voxpen.app.ime

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import timber.log.Timber
import java.io.ByteArrayOutputStream

class AudioRecorder(private val context: Context) {
    private val lock = Any()
    private var audioRecord: AudioRecord? = null
    private var recordingThread: Thread? = null
    private var pcmOutput: ByteArrayOutputStream? = null
    private var activeSession: java.util.concurrent.atomic.AtomicBoolean? = null

    @Volatile
    private var isRecording = false

    fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    /** Never replace a running recorder or its buffer. */
    fun startRecording(): Boolean = synchronized(lock) {
        if (audioRecord != null || recordingThread != null || isRecording) {
            Timber.w("AudioRecorder already recording")
            return@synchronized false
        }
        if (!hasPermission()) return@synchronized false
        val bufferSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
        if (bufferSize <= 0) {
            Timber.e("Invalid recording buffer size: %d", bufferSize)
            return@synchronized false
        }
        val recorder = createAudioRecord(bufferSize) ?: return@synchronized false
        val buffer = ByteArrayOutputStream()
        try {
            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                recorder.release()
                return@synchronized false
            }
            audioRecord = recorder
            pcmOutput = buffer
            isRecording = true
            val running = java.util.concurrent.atomic.AtomicBoolean(true)
            activeSession = running
            recordingThread = Thread {
                val data = ByteArray(bufferSize)
                while (running.get()) {
                    val read = recorder.read(data, 0, data.size)
                    if (read > 0) {
                        synchronized(buffer) { buffer.write(data, 0, read) }
                    } else if (read < 0) {
                        Timber.w("AudioRecord read error: %d", read)
                        break
                    }
                }
            }.apply { start() }
            Timber.d("Recording started")
            true
        } catch (e: Exception) {
            Timber.w(e, "AudioRecorder start failed")
            isRecording = false
            activeSession?.set(false)
            activeSession = null
            audioRecord = null
            pcmOutput = null
            recordingThread = null
            runCatching { recorder.stop() }
            runCatching { recorder.release() }
            false
        }
    }

    private fun createAudioRecord(bufferSize: Int): AudioRecord? {
        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                CHANNEL_CONFIG,
                AUDIO_FORMAT,
                bufferSize,
            )
        } catch (e: Exception) {
            Timber.w(e, "AudioRecord initialization failed")
            return null
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            Timber.e("AudioRecord failed to initialize")
            recorder.release()
            return null
        }
        return recorder
    }

    fun stopRecording(): ByteArray {
        val recorder: AudioRecord?
        val worker: Thread?
        val output: ByteArrayOutputStream?
        synchronized(lock) {
            isRecording = false
            activeSession?.set(false)
            recorder = audioRecord
            worker = recordingThread
            output = pcmOutput
        }
        runCatching { recorder?.stop() }.onFailure { Timber.w(it, "AudioRecord stop failed") }
        worker?.join(STOP_TIMEOUT_MS)
        if (worker?.isAlive == true) {
            Timber.w("AudioRecord worker did not stop within timeout; dropping incomplete recording")
            runCatching { recorder?.release() }
            worker.join(STOP_TIMEOUT_MS)
        }
        val bytes = if (worker?.isAlive == true) {
            ByteArray(0)
        } else {
            output?.let { synchronized(it) { it.toByteArray() } } ?: ByteArray(0)
        }
        synchronized(lock) {
            if (audioRecord === recorder) {
                audioRecord = null
                recordingThread = null
                pcmOutput = null
                activeSession = null
            }
        }
        if (worker?.isAlive != true) runCatching { recorder?.release() }
        Timber.d("Recording stopped, captured %d bytes", bytes.size)
        return bytes
    }

    fun release() {
        if (audioRecord != null || isRecording) stopRecording()
    }

    companion object {
        const val SAMPLE_RATE = 16000
        const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
        private const val STOP_TIMEOUT_MS = 2000L
    }
}
