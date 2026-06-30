package com.cssmodem

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.*

class CssRx(private val onSymbolReceived: (symbol: Int, score: Float) -> Unit) {

    private val windowSamples   = (CssModem.PREAMBLE_LEN + 4) * CssModem.N
    private val chunkSamples    = CssModem.N
    private val cooldownSamples = (CssModem.PREAMBLE_LEN + 3).toLong() * CssModem.N

    private var audioRecord: AudioRecord? = null
    private var job:         Job?         = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    // ── Public API ────────────────────────────────────────────────────────────

    fun startListening() {
        if (job?.isActive == true) return
        val record = buildAudioRecord()
        if (record.state != AudioRecord.STATE_INITIALIZED) { record.release(); return }
        audioRecord = record
        record.startRecording()
        job = scope.launch { rxLoop(record) }
    }

    fun stopListening() {
        job?.cancel(); job = null
        audioRecord?.runCatching { stop() }
        audioRecord?.runCatching { release() }
        audioRecord = null
    }

    fun release() { stopListening(); scope.cancel() }

    // ── RX loop ───────────────────────────────────────────────────────────────

    private suspend fun rxLoop(record: AudioRecord) {
        val window       = FloatArray(windowSamples)
        // Read as 16-bit PCM — universally supported on all Android devices.
        // ENCODING_PCM_FLOAT is optional and rejected by many OEMs.
        val chunk16      = ShortArray(chunkSamples)
        val chunkF       = FloatArray(chunkSamples)
        var totalRead    = 0L
        var lastDecodeAt = Long.MIN_VALUE / 2L

        while (currentCoroutineContext().isActive) {
            val got = record.read(chunk16, 0, chunkSamples)
            if (got <= 0) continue

            // Convert S16 → float [-1, 1]
            for (i in 0 until got) chunkF[i] = chunk16[i] / 32768.0f

            System.arraycopy(window, got, window, 0, windowSamples - got)
            System.arraycopy(chunkF, 0, window, windowSamples - got, got)
            totalRead += got

            if (totalRead - lastDecodeAt < cooldownSamples) continue
            if (totalRead < windowSamples) continue

            val pos = CssModem.nativeFindPreamble(window, CssModem.DETECT_THRESHOLD)
            if (pos < 0) continue

            val dataStart = pos + CssModem.PREAMBLE_LEN * CssModem.N
            val dataEnd   = dataStart + CssModem.N
            if (dataEnd > windowSamples) continue

            val symbol = CssModem.nativeDemodulate(window.sliceArray(dataStart until dataEnd))
            val score  = CssModem.nativePreambleScore(window, pos)
            lastDecodeAt = totalRead

            withContext(Dispatchers.Main) { onSymbolReceived(symbol, score) }
        }
    }

    // ── AudioRecord builder ───────────────────────────────────────────────────

    private fun buildAudioRecord(): AudioRecord {
        // Use PCM_16BIT — supported on every Android device.
        val minBuf   = AudioRecord.getMinBufferSize(
            CssModem.FS, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val bufBytes = maxOf(minBuf, windowSamples * 2 /* 2 bytes per S16 sample */)
        val fmt = AudioFormat.Builder()
            .setSampleRate(CssModem.FS)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()
        // UNPROCESSED bypasses Android's noise suppression / AGC — essential for
        // near-ultrasonic signals that voice processing would otherwise attenuate.
        // Fall back to MIC if the device doesn't support UNPROCESSED.
        for (src in intArrayOf(MediaRecorder.AudioSource.UNPROCESSED, MediaRecorder.AudioSource.MIC)) {
            try {
                val r = AudioRecord.Builder()
                    .setAudioSource(src)
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(bufBytes)
                    .build()
                if (r.state == AudioRecord.STATE_INITIALIZED) return r
                r.release()
            } catch (_: Exception) { }
        }
        // Last-resort direct constructor (always available)
        @Suppress("DEPRECATION")
        return AudioRecord(
            MediaRecorder.AudioSource.MIC, CssModem.FS,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufBytes
        )
    }
}
