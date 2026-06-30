#include <jni.h>
#include <cmath>
#include <cstring>
#include <android/log.h>

#define LOG_TAG "CssCore"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  LOG_TAG, __VA_ARGS__)

// ─── Modem parameters (must match CssModem.kt) ───────────────────────────────
static constexpr int   FS        = 48000;
static constexpr float BW        = 4000.0f;
static constexpr float F_CENTER  = 8000.0f;
static constexpr int   SF        = 7;
static constexpr int   N         = 1 << SF;   // 128 samples/symbol = 32 ms @ BW4k
static constexpr float PI2       = 2.0f * static_cast<float>(M_PI);
static constexpr float T_SYM     = static_cast<float>(N) / FS;   // symbol duration (s)

// ─── Precomputed tables ───────────────────────────────────────────────────────
// All tables are N samples long, initialised once by ensure_tables().
static float g_chirp_i[N];     // Re{ base up-chirp at baseband }
static float g_chirp_q[N];     // Im{ base up-chirp at baseband }
static float g_carrier_i[N];   // cos(2π f_center k/FS)
static float g_carrier_q[N];   // sin(2π f_center k/FS)
static bool  g_ready = false;

static void ensure_tables() {
    if (g_ready) return;
    for (int k = 0; k < N; k++) {
        const float t = static_cast<float>(k) / FS;
        // Up-chirp: instantaneous freq sweeps -BW/2 → +BW/2 over T_SYM
        // phase = 2π ∫₀ᵗ f(τ)dτ = 2π[-BW/2·t + BW/(2T)·t²]
        const float cp = PI2 * (-BW / 2.0f * t + BW / (2.0f * T_SYM) * t * t);
        g_chirp_i[k]   = cosf(cp);
        g_chirp_q[k]   = sinf(cp);
        // Carrier
        const float ct = PI2 * F_CENTER * t;
        g_carrier_i[k] = cosf(ct);
        g_carrier_q[k] = sinf(ct);
    }
    g_ready = true;
    LOGI("Tables ready: SF=%d N=%d FS=%d BW=%.0f Fc=%.0f", SF, N, FS, BW, F_CENTER);
}

// ─── Minimal Cooley-Tukey radix-2 FFT (N must be power of 2) ─────────────────
struct Cx { float r, i; };

static inline Cx cx_mul(Cx a, Cx b) {
    return { a.r*b.r - a.i*b.i, a.r*b.i + a.i*b.r };
}

static void fft_inplace(Cx* x, int n) {
    // Bit-reversal permutation
    for (int i = 1, j = 0; i < n; i++) {
        int bit = n >> 1;
        for (; j & bit; bit >>= 1) j ^= bit;
        j ^= bit;
        if (i < j) { Cx tmp = x[i]; x[i] = x[j]; x[j] = tmp; }
    }
    // Butterfly stages
    for (int len = 2; len <= n; len <<= 1) {
        const float ang  = -PI2 / static_cast<float>(len);
        const Cx wlen    = { cosf(ang), sinf(ang) };
        for (int i = 0; i < n; i += len) {
            Cx w = { 1.0f, 0.0f };
            for (int j = 0; j < len / 2; j++) {
                Cx u = x[i + j];
                Cx v = cx_mul(x[i + j + len/2], w);
                x[i + j]         = { u.r + v.r, u.i + v.i };
                x[i + j + len/2] = { u.r - v.r, u.i - v.i };
                w = cx_mul(w, wlen);
            }
        }
    }
}

// ─── Modulate one symbol → N RF float samples ────────────────────────────────
// symbol: 0 … N-1.  RF = Re{ shifted_IQ · carrier }.
static void css_modulate(int symbol, float* out) {
    ensure_tables();
    for (int k = 0; k < N; k++) {
        const int src  = (k - symbol + N) % N;   // cyclic shift (matches np.roll)
        const float qi = g_chirp_i[src];
        const float qq = g_chirp_q[src];
        // Upconvert: Re{(qi + j·qq)·(ci + j·sq)} = qi·ci − qq·sq
        out[k] = qi * g_carrier_i[k] - qq * g_carrier_q[k];
    }
}

// ─── Demodulate one N-sample RF block → symbol ───────────────────────────────
// Phase-invariant: magnitude of FFT bins is independent of carrier phase offset,
// so this works correctly regardless of where in the recording the block sits.
static int css_demodulate(const float* in) {
    ensure_tables();
    Cx buf[N];
    for (int k = 0; k < N; k++) {
        // Downconvert: in[k] · exp(−j·2π·Fc·k/FS) = in[k]·(ci − j·sq)
        const float bb_i =  in[k] * g_carrier_i[k];
        const float bb_q = -in[k] * g_carrier_q[k];
        // Dechirp: multiply by conj(up_chirp) = chirp_i − j·chirp_q
        buf[k].r = bb_i * g_chirp_i[k] + bb_q * g_chirp_q[k];
        buf[k].i = bb_q * g_chirp_i[k] - bb_i * g_chirp_q[k];
    }
    fft_inplace(buf, N);
    int   peak_bin = 0;
    float peak_mag = 0.0f;
    for (int k = 0; k < N; k++) {
        const float mag = buf[k].r * buf[k].r + buf[k].i * buf[k].i;
        if (mag > peak_mag) { peak_mag = mag; peak_bin = k; }
    }
    return peak_bin;
}

// ─── Preamble score: peak/mean of dechirp FFT magnitudes ─────────────────────
// Pure up-chirp (symbol=0) gives score ≈ N (all energy in one bin).
// Random noise gives score ≈ 2–3.  Use threshold ≈ N/8 = 16.
static float preamble_score(const float* in) {
    ensure_tables();
    Cx buf[N];
    for (int k = 0; k < N; k++) {
        const float bb_i =  in[k] * g_carrier_i[k];
        const float bb_q = -in[k] * g_carrier_q[k];
        buf[k].r = bb_i * g_chirp_i[k] + bb_q * g_chirp_q[k];
        buf[k].i = bb_q * g_chirp_i[k] - bb_i * g_chirp_q[k];
    }
    fft_inplace(buf, N);
    float sum = 0.0f, peak = 0.0f;
    for (int k = 0; k < N; k++) {
        const float mag = sqrtf(buf[k].r * buf[k].r + buf[k].i * buf[k].i);
        if (mag > peak) peak = mag;
        sum += mag;
    }
    const float mean = sum / N;
    return (mean > 1e-9f) ? peak / mean : 0.0f;
}

// ─── JNI exports ─────────────────────────────────────────────────────────────
extern "C" {

JNIEXPORT jfloatArray JNICALL
Java_com_cssmodem_CssModem_nativeModulate(JNIEnv* env, jobject, jint symbol) {
    float buf[N];
    css_modulate(static_cast<int>(symbol), buf);
    jfloatArray out = env->NewFloatArray(N);
    env->SetFloatArrayRegion(out, 0, N, buf);
    return out;
}

JNIEXPORT jint JNICALL
Java_com_cssmodem_CssModem_nativeDemodulate(JNIEnv* env, jobject, jfloatArray jsamples) {
    jfloat* ptr = env->GetFloatArrayElements(jsamples, nullptr);
    const int sym = css_demodulate(ptr);
    env->ReleaseFloatArrayElements(jsamples, ptr, JNI_ABORT);
    return sym;
}

JNIEXPORT jfloatArray JNICALL
Java_com_cssmodem_CssModem_nativeGenerateUpChirp(JNIEnv* env, jobject) {
    float buf[N];
    css_modulate(0, buf);   // symbol=0 → no cyclic shift = base up-chirp
    jfloatArray out = env->NewFloatArray(N);
    env->SetFloatArrayRegion(out, 0, N, buf);
    return out;
}

JNIEXPORT jfloatArray JNICALL
Java_com_cssmodem_CssModem_nativeGenerateDownChirp(JNIEnv* env, jobject) {
    ensure_tables();
    float buf[N];
    for (int k = 0; k < N; k++) {
        const float t     = static_cast<float>(k) / FS;
        const float phase = PI2 * (BW / 2.0f * t - BW / (2.0f * T_SYM) * t * t);
        const float qi    = cosf(phase);
        const float qq    = sinf(phase);
        buf[k] = qi * g_carrier_i[k] - qq * g_carrier_q[k];
    }
    jfloatArray out = env->NewFloatArray(N);
    env->SetFloatArrayRegion(out, 0, N, buf);
    return out;
}

// Average preamble_score over K consecutive N-sample windows starting at pos.
// Fewer windows are used if the buffer runs short.
static float multi_chirp_score(const float* data, int pos, int K, int buf_len) {
    float sum  = 0.0f;
    int   used = 0;
    for (int i = 0; i < K; i++) {
        const int start = pos + i * N;
        if (start + N > buf_len) break;
        sum += preamble_score(data + start);
        used++;
    }
    return used > 0 ? sum / used : 0.0f;
}

// Find preamble in buffer — returns first sample of preamble, or -1.
// Coarse pass uses K=4 chirp average (fast); fine pass uses K=8 (full preamble).
// Averaging across all 8 up-chirps gives ~3× more effective SNR than single-window
// and rejects sporadic noise spikes that only correlate in one window.
JNIEXPORT jint JNICALL
Java_com_cssmodem_CssModem_nativeFindPreamble(JNIEnv* env, jobject,
                                               jfloatArray jbuf,
                                               jfloat threshold) {
    const jsize len  = env->GetArrayLength(jbuf);
    jfloat*    data  = env->GetFloatArrayElements(jbuf, nullptr);

    // Coarse pass: N/4 hop, average over 4 consecutive chirps.
    const int K_COARSE = 4;
    const int step     = N / 4;
    int   best_pos   = -1;
    float best_score = 0.0f;

    for (int pos = 0; pos + K_COARSE * N <= len; pos += step) {
        const float sc = multi_chirp_score(data, pos, K_COARSE, len);
        if (sc > best_score) { best_score = sc; best_pos = pos; }
    }

    // Throttled diagnostic log — only log when score is above 40 % of threshold
    static int s_call = 0;
    if ((++s_call % 100 == 0) || best_score > threshold * 0.4f) {
        LOGI("FindPreamble[%d] coarseBest=%.1f thresh=%.1f", s_call, best_score, (float)threshold);
    }

    // Gate at 30 % of threshold — below this no point running the expensive fine pass.
    if (best_score < threshold * 0.3f) {
        env->ReleaseFloatArrayElements(jbuf, data, JNI_ABORT);
        return -1;
    }

    // Fine pass: single-sample steps, full 8-chirp average for maximum SNR.
    const int K_FINE = 8;   // = PREAMBLE_UP
    const int lo = (best_pos - N / 2 > 0)                  ? best_pos - N / 2 : 0;
    const int hi = (best_pos + N / 2 + K_FINE * N <= len)  ? best_pos + N / 2 : len - K_FINE * N;
    for (int pos = lo; pos <= hi; pos++) {
        const float sc = multi_chirp_score(data, pos, K_FINE, len);
        if (sc > best_score) { best_score = sc; best_pos = pos; }
    }

    if (best_score >= threshold) {
        LOGI("Preamble found at %d score=%.1f", best_pos, best_score);
        env->ReleaseFloatArrayElements(jbuf, data, JNI_ABORT);
        return best_pos;
    }

    env->ReleaseFloatArrayElements(jbuf, data, JNI_ABORT);
    return -1;
}

// Return the preamble score at a specific offset (for debugging from Kotlin).
JNIEXPORT jfloat JNICALL
Java_com_cssmodem_CssModem_nativePreambleScore(JNIEnv* env, jobject,
                                                jfloatArray jbuf, jint offset) {
    jfloat* data = env->GetFloatArrayElements(jbuf, nullptr);
    const float sc = preamble_score(data + offset);
    env->ReleaseFloatArrayElements(jbuf, data, JNI_ABORT);
    return sc;
}

} // extern "C"
