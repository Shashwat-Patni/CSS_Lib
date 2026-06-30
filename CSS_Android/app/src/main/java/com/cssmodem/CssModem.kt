package com.cssmodem

/**
 * JNI wrapper + TX buffer builder.
 * All DSP math lives in css_core.cpp; this object is just the Kotlin surface.
 */
object CssModem {

    init {
        System.loadLibrary("css_core")
    }

    // ── Parameters (must match css_core.cpp) ─────────────────────────────────
    const val FS = 48_000
    const val SF = 7
    const val N  = 1 shl SF          // 128 samples per symbol
    const val MAX_SYMBOL = N - 1     // 127

    const val PREAMBLE_UP   = 8
    const val PREAMBLE_DOWN = 2
    const val PREAMBLE_LEN  = PREAMBLE_UP + PREAMBLE_DOWN   // 10 chirps

    // Multi-chirp average peak/mean threshold (averages 8 consecutive up-chirps).
    // At 8 kHz: real preamble averages ~35, background noise averages ~4.
    const val DETECT_THRESHOLD = 15.0f

    // ── Native functions ──────────────────────────────────────────────────────
    external fun nativeModulate(symbol: Int): FloatArray
    external fun nativeDemodulate(samples: FloatArray): Int
    external fun nativeGenerateUpChirp(): FloatArray
    external fun nativeGenerateDownChirp(): FloatArray

    /** Returns sample offset of preamble start, or -1 if not found. */
    external fun nativeFindPreamble(buf: FloatArray, threshold: Float): Int

    /** Returns raw peak/mean score at a given offset (for debugging). */
    external fun nativePreambleScore(buf: FloatArray, offset: Int): Float

    // ── TX helper ────────────────────────────────────────────────────────────
    /** Build the full waveform: 8 up-chirps + 2 down-chirps + 1 data symbol. */
    fun buildTxBuffer(symbol: Int): FloatArray {
        require(symbol in 0..MAX_SYMBOL) { "Symbol $symbol out of range [0, $MAX_SYMBOL]" }

        val totalSamples = (PREAMBLE_LEN + 1) * N
        val buf          = FloatArray(totalSamples)
        val upChirp      = nativeGenerateUpChirp()
        val downChirp    = nativeGenerateDownChirp()

        var offset = 0
        repeat(PREAMBLE_UP)   { upChirp.copyInto(buf, offset);   offset += N }
        repeat(PREAMBLE_DOWN) { downChirp.copyInto(buf, offset);  offset += N }
        nativeModulate(symbol).copyInto(buf, offset)

        // Normalise to [-1, 1]
        val peak = buf.maxOfOrNull { kotlin.math.abs(it) } ?: 1f
        if (peak > 0f) buf.forEachIndexed { i, v -> buf[i] = v / peak }

        return buf
    }
}
