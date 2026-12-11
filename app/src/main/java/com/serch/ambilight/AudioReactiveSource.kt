package com.serch.ambilight

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlin.math.cos
import kotlin.math.sqrt

/**
 * Analizador de micrófono muy ligero: 8 bandas con Goertzel sobre ventanas de
 * 1024 muestras a 22 kHz. No usa FFT completa ni librerías externas.
 */
class AudioReactiveSource {

    @Volatile
    var levels: FloatArray = FloatArray(BANDS)
        private set

    @Volatile
    var running: Boolean = false
        private set

    private var record: AudioRecord? = null
    private var thread: Thread? = null
    private val smoothed = FloatArray(BANDS)
    private val values = DoubleArray(WINDOW)
    private val levelBuffers = arrayOf(FloatArray(BANDS), FloatArray(BANDS))
    private var levelBufIdx = 0
    private val frequencies = floatArrayOf(60f, 120f, 250f, 500f, 1000f, 2000f, 4000f, 8000f)

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (running) return true
        val min = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (min <= 0) return false
        val bufferSize = maxOf(min, WINDOW * 4)
        val rec = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )
        }.getOrNull() ?: return false
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { rec.release() }
            return false
        }
        record = rec
        running = true
        runCatching { rec.startRecording() }
        thread = Thread({ loop(rec) }, "serch-audio").apply {
            isDaemon = true
            start()
        }
        return true
    }

    fun stop() {
        running = false
        thread?.join(300)
        thread = null
        val rec = record
        record = null
        runCatching { rec?.stop() }
        runCatching { rec?.release() }
        for (buf in levelBuffers) java.util.Arrays.fill(buf, 0f)
        levels = levelBuffers[0]
        java.util.Arrays.fill(smoothed, 0f)
    }

    private fun loop(rec: AudioRecord) {
        val window = ShortArray(WINDOW)
        while (running) {
            val read = runCatching { rec.read(window, 0, window.size) }.getOrDefault(-1)
            if (read <= 0) {
                if (read < 0) break
                continue
            }
            val n = minOf(read, WINDOW)
            for (i in 0 until n) values[i] = window[i].toDouble() / 32768.0

            for (b in 0 until BANDS) {
                val raw = goertzel(values, n, frequencies[b], SAMPLE_RATE)
                // Escala logarítmica suave: el oído y los LEDs agradecen el rango.
                val scaled = (raw * 14.0).toFloat().coerceIn(0f, 1f)
                val target = sqrt(scaled)
                val prev = smoothed[b]
                val alpha = if (target > prev) 0.55f else 0.16f
                smoothed[b] = prev + (target - prev) * alpha
            }
            val outBuf = levelBuffers[levelBufIdx]
            levelBufIdx = levelBufIdx xor 1
            System.arraycopy(smoothed, 0, outBuf, 0, BANDS)
            levels = outBuf
        }
    }

    private fun goertzel(samples: DoubleArray, n: Int, freq: Float, sampleRate: Int): Double {
        if (n == 0) return 0.0
        val k = (0.5 + (n * freq) / sampleRate).toInt()
        val w = (2.0 * Math.PI * k) / n
        val coeff = 2.0 * cos(w)
        var s0 = 0.0
        var s1 = 0.0
        var s2 = 0.0
        for (i in 0 until n) {
            s0 = samples[i] + coeff * s1 - s2
            s2 = s1
            s1 = s0
        }
        val power = s1 * s1 + s2 * s2 - coeff * s1 * s2
        return sqrt(power.coerceAtLeast(0.0)) / n
    }

    companion object {
        const val BANDS = 8
        const val SAMPLE_RATE = 22050
        const val WINDOW = 1024
    }
}
