package com.cssmodem

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import kotlinx.coroutines.delay

class CssTx(context: Context) {

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val audioTrack: AudioTrack

    init {
        val minBuf = AudioTrack.getMinBufferSize(
            CssModem.FS,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_FLOAT
        )
        val neededBytes = (CssModem.PREAMBLE_LEN + 2) * CssModem.N * Float.SIZE_BYTES
        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(CssModem.FS)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuf, neededBytes))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    suspend fun sendSymbol(symbol: Int) {
        if (audioTrack.state != AudioTrack.STATE_INITIALIZED) return

        // Force media volume to max so output is audible
        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, maxVol, 0)

        val buf = CssModem.buildTxBuffer(symbol)
        audioTrack.play()
        audioTrack.write(buf, 0, buf.size, AudioTrack.WRITE_BLOCKING)

        // Wait for hardware to drain the buffer before stopping
        val durationMs = buf.size.toLong() * 1000L / CssModem.FS
        delay(durationMs + 200L)

        audioTrack.stop()
        audioTrack.flush()
    }

    fun release() {
        if (audioTrack.state == AudioTrack.STATE_INITIALIZED) audioTrack.release()
    }
}
