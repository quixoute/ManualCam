package com.sourav.manualcam

import android.annotation.SuppressLint
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max

/**
 * Level meter for the selected microphone while NOT recording, so you can see that the phone
 * mic / USB receiver (e.g. DJI Mic Mini) is really delivering sound before you press REC.
 * It must be stopped before MediaRecorder takes the input.
 */
class AudioMeter(private val onLevel: (Int) -> Unit) {
    @Volatile private var running = false
    private var thread: Thread? = null
    private var record: AudioRecord? = null

    @SuppressLint("MissingPermission")   // RECORD_AUDIO is requested by MainActivity before this runs
    fun start(device: AudioDeviceInfo?) {
        stop()
        val rates = device?.sampleRates ?: IntArray(0)
        val rate = if (rates.isEmpty() || 48000 in rates) 48000 else (rates.maxOrNull() ?: 48000)

        var rec: AudioRecord? = null
        for (channels in listOf(AudioFormat.CHANNEL_IN_MONO, AudioFormat.CHANNEL_IN_STEREO)) {
            val minBuf = AudioRecord.getMinBufferSize(rate, channels, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuf <= 0) continue
            val r = try {
                AudioRecord(MediaRecorder.AudioSource.MIC, rate, channels, AudioFormat.ENCODING_PCM_16BIT, minBuf * 2)
            } catch (e: Exception) {
                null
            }
            if (r != null && r.state == AudioRecord.STATE_INITIALIZED) { rec = r; break }
            r?.release()
        }
        val r = rec ?: return
        if (device != null) r.setPreferredDevice(device)
        try {
            r.startRecording()
        } catch (e: Exception) {
            r.release()
            return
        }
        if (r.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            r.release()
            return
        }
        record = r
        running = true
        thread = Thread {
            val buf = ShortArray(2048)
            while (running) {
                val n = r.read(buf, 0, buf.size)
                if (n <= 0) break
                var peak = 0
                for (i in 0 until n) peak = max(peak, abs(buf[i].toInt()))
                onLevel(levelFromPeak(peak))
            }
        }.also { it.isDaemon = true; it.start() }
    }

    fun stop() {
        running = false
        try { thread?.join(300) } catch (e: InterruptedException) {}
        thread = null
        try { record?.stop() } catch (e: Exception) {}
        try { record?.release() } catch (e: Exception) {}
        record = null
        onLevel(0)
    }

    companion object {
        /** 16-bit sample peak (0..32767) -> 0..100, where 0 = -60 dBFS and 100 = full scale. */
        fun levelFromPeak(peak: Int): Int {
            if (peak <= 0) return 0
            val db = 20.0 * log10(peak / 32768.0)
            return (((db + 60.0) / 60.0) * 100.0).toInt().coerceIn(0, 100)
        }
    }
}
