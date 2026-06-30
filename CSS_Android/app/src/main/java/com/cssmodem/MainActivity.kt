package com.cssmodem

import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import kotlin.math.sin

class MainActivity : AppCompatActivity() {

    private var tx: CssTx? = null
    private var rx: CssRx? = null

    private lateinit var etSymbol:    EditText
    private lateinit var btnSend:     Button
    private lateinit var btnSelfTest: Button
    private lateinit var btnTone:     Button
    private lateinit var btnListen:   Button
    private lateinit var btnStop:     Button
    private lateinit var tvTx:        TextView
    private lateinit var tvRx:        TextView
    private lateinit var tvStatus:    TextView
    private lateinit var tvResult:    TextView

    /** Symbol sent during Self Test — compared with RX to show PASS/FAIL. Null for plain Send. */
    private var lastTxSymbol: Int? = null

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // Volume buttons control media volume while this app is open
        volumeControlStream = AudioManager.STREAM_MUSIC

        etSymbol    = findViewById(R.id.et_symbol)
        btnSend     = findViewById(R.id.btn_send)
        btnSelfTest = findViewById(R.id.btn_self_test)
        btnTone     = findViewById(R.id.btn_tone)
        btnListen   = findViewById(R.id.btn_listen)
        btnStop     = findViewById(R.id.btn_stop)
        tvTx        = findViewById(R.id.tv_tx)
        tvRx        = findViewById(R.id.tv_rx)
        tvStatus    = findViewById(R.id.tv_status)
        tvResult    = findViewById(R.id.tv_result)

        try {
            tx = CssTx(this)
            rx = CssRx { symbol, score ->
                tvRx.text     = "RX: $symbol  (score: ${"%.1f".format(score)})"
                tvStatus.text = "Received $symbol"
                val last = lastTxSymbol
                if (last != null) {
                    lastTxSymbol = null
                    val ok = symbol == last
                    tvResult.text = if (ok) "PASS ✓  TX=$last → RX=$symbol"
                                    else     "FAIL ✗  TX=$last → RX=$symbol"
                    tvResult.setTextColor(
                        if (ok) 0xFF2E7D32.toInt() else 0xFFC62828.toInt()
                    )
                }
            }
        } catch (e: Exception) {
            tvStatus.text = "Init failed: ${e.javaClass.simpleName}: ${e.message}"
            setButtonsEnabled(false)
            return
        }

        // Plain 1 kHz beep — confirms speaker is working before testing the chirp
        btnTone.setOnClickListener {
            tvStatus.text = "Playing 1 kHz test tone…"
            scope.launch(Dispatchers.IO) { playTestTone() }
        }

        btnSend.setOnClickListener {
            val sym = symbolFromInput()
            tvTx.text = "TX: $sym"
            doSend(sym)
        }

        // Self Test: start RX, wait for AudioRecord to warm up, then TX.
        // AudioRecord.startRecording() returns before the hardware is actually
        // delivering samples — without the delay, TX fires before the first
        // audioRecord.read() call, and the burst scrolls past before detection.
        btnSelfTest.setOnClickListener {
            val sym = symbolFromInput()
            if (!hasMicPermission()) { requestMicPermission(selfTest = true); return@setOnClickListener }
            tvRx.text    = "RX: —"
            tvResult.text = ""
            lastTxSymbol  = sym
            setTxBusy(true)
            scope.launch {
                withContext(Dispatchers.IO) { rx?.startListening() }
                tvStatus.text = "RX warming up…"
                delay(600)          // let AudioRecord fill its kernel buffer and start the loop
                tvTx.text = "TX: $sym"
                tvStatus.text = "Sending $sym…"
                withContext(Dispatchers.IO) { tx?.sendSymbol(sym) }
                tvStatus.text = "Sent $sym — waiting for RX"
                setTxBusy(false)
            }
        }

        btnListen.setOnClickListener {
            if (!hasMicPermission()) { requestMicPermission(selfTest = false); return@setOnClickListener }
            rx?.startListening()
            tvRx.text     = "RX: —"
            tvStatus.text = "Listening…"
        }

        btnStop.setOnClickListener {
            rx?.stopListening()
            tvStatus.text = "Stopped"
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private fun symbolFromInput() =
        etSymbol.text.toString().toIntOrNull()?.coerceIn(0, CssModem.MAX_SYMBOL) ?: 42

    private fun doSend(sym: Int) {
        setTxBusy(true)
        tvStatus.text = "Sending $sym… (turn volume up!)"
        scope.launch(Dispatchers.IO) {
            tx?.sendSymbol(sym)
            withContext(Dispatchers.Main) {
                tvStatus.text = "Sent $sym — waiting for RX"
                setTxBusy(false)
            }
        }
    }

    private fun setTxBusy(busy: Boolean) {
        btnSend.isEnabled     = !busy
        btnSelfTest.isEnabled = !busy
        btnTone.isEnabled     = !busy
        btnSend.text          = if (busy) "Sending…" else "Send Chirp"
    }

    private fun setButtonsEnabled(on: Boolean) {
        listOf(btnSend, btnSelfTest, btnTone, btnListen).forEach { it.isEnabled = on }
    }

    /** Plays a 1 kHz sine wave for 500 ms — pure audio-path sanity check. */
    private suspend fun playTestTone() {
        val durationSamples = CssModem.FS / 2        // 500 ms
        val buf = FloatArray(durationSamples) { i ->
            (0.8f * sin(2.0 * Math.PI * 1000.0 * i / CssModem.FS)).toFloat()
        }

        val minBuf = AudioTrack.getMinBufferSize(
            CssModem.FS, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT
        )
        val track = AudioTrack.Builder()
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
            .setBufferSizeInBytes(maxOf(minBuf, durationSamples * Float.SIZE_BYTES))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        track.play()
        track.write(buf, 0, buf.size, AudioTrack.WRITE_BLOCKING)
        delay(600)
        track.stop()
        track.release()

        withContext(Dispatchers.Main) {
            tvStatus.text = "Test tone done — did you hear a 1 kHz beep?"
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
        tx?.release()
        rx?.release()
    }

    // ── Permission handling ───────────────────────────────────────────────────

    private fun hasMicPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED

    private fun requestMicPermission(selfTest: Boolean) {
        ActivityCompat.requestPermissions(
            this, arrayOf(Manifest.permission.RECORD_AUDIO),
            if (selfTest) REQUEST_MIC_SELFTEST else REQUEST_MIC
        )
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
        if (!granted) { tvStatus.text = "Microphone permission denied"; return }
        when (requestCode) {
            REQUEST_MIC -> { rx?.startListening(); tvStatus.text = "Listening…" }
            REQUEST_MIC_SELFTEST -> {
                val sym = symbolFromInput()
                rx?.startListening(); tvTx.text = "TX: $sym"; doSend(sym)
            }
        }
    }

    companion object {
        private const val REQUEST_MIC          = 1
        private const val REQUEST_MIC_SELFTEST = 2
    }
}
