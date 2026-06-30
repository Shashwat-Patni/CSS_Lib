"""
Visual inspection tool for CSS chirp WAV files.
Shows: waveform, spectrogram, and per-symbol dechirp FFT peaks.

Usage:
    python css_inspect.py <wav_file> <n_symbols>
    python css_inspect.py test_tx.wav 8
"""

import sys
import numpy as np
import matplotlib.pyplot as plt
import scipy.signal as signal
from css_modem import load_wav, FS, BW, F_CENTER, SF, N, _UP_CHIRP, _find_preamble


def inspect(wav_file: str, n_symbols: int):
    pcm = load_wav(wav_file)
    duration_ms = len(pcm) / FS * 1000
    print(f"Loaded {wav_file}: {len(pcm)} samples, {duration_ms:.0f} ms")

    # Downconvert and filter (same as demodulator)
    t  = np.arange(len(pcm)) / FS
    bb = pcm * np.exp(-2j * np.pi * F_CENTER * t)
    nyq    = FS / 2
    cutoff = (BW / 2 + 500) / nyq
    b, a   = signal.butter(4, cutoff, btype='low')
    bb     = signal.lfilter(b, a, bb)

    preamble_start = _find_preamble(bb)
    if preamble_start < 0:
        print("WARNING: preamble not found — plotting full signal without alignment")
        preamble_start = 0
    else:
        print(f"Preamble found at sample {preamble_start} ({preamble_start/FS*1000:.1f} ms)")

    data_start = preamble_start + N * 10

    fig, axes = plt.subplots(3, 1, figsize=(14, 9))
    fig.suptitle(f"CSS Chirp Inspection — {wav_file}", fontsize=12)

    # Panel 1: RF waveform
    ax = axes[0]
    t_axis = np.arange(len(pcm)) / FS * 1000
    ax.plot(t_axis, pcm, linewidth=0.4, color='steelblue')
    ax.axvline(preamble_start / FS * 1000, color='red', linestyle='--', label='preamble start')
    ax.axvline(data_start / FS * 1000, color='green', linestyle='--', label='data start')
    ax.set_ylabel("Amplitude")
    ax.set_xlabel("Time (ms)")
    ax.set_title("RF waveform")
    ax.legend(fontsize=8)

    # Panel 2: Spectrogram
    ax = axes[1]
    f_spec, t_spec, Sxx = signal.spectrogram(
        pcm, fs=FS, nperseg=512, noverlap=448,
        window='hann', scaling='spectrum'
    )
    freq_mask = (f_spec >= 17000) & (f_spec <= 23000)
    ax.pcolormesh(
        t_spec * 1000, f_spec[freq_mask] / 1000,
        10 * np.log10(Sxx[freq_mask] + 1e-12),
        shading='gouraud', cmap='inferno'
    )
    ax.set_ylabel("Frequency (kHz)")
    ax.set_xlabel("Time (ms)")
    ax.set_title("Spectrogram (17–23 kHz)")
    ax.axvline(preamble_start / FS * 1000, color='cyan', linestyle='--', linewidth=0.8)
    ax.axvline(data_start / FS * 1000, color='lime', linestyle='--', linewidth=0.8)

    # Panel 3: Dechirp FFT per symbol (shows peak bin = decoded symbol)
    ax = axes[2]
    for i in range(min(n_symbols, 8)):
        block_start = data_start + i * N
        block_end   = block_start + N
        if block_end > len(bb):
            break
        block     = bb[block_start:block_end]
        dechirped = block * np.conj(_UP_CHIRP)
        spectrum  = np.abs(np.fft.fft(dechirped, n=N))
        peak_bin  = int(np.argmax(spectrum))
        ax.plot(spectrum / np.max(spectrum), alpha=0.6, linewidth=0.8,
                label=f"sym{i}→{peak_bin}")

    ax.set_xlabel("Bin (= symbol value)")
    ax.set_ylabel("Normalised magnitude")
    ax.set_title("Dechirp FFT per symbol (peak bin = decoded value)")
    ax.legend(fontsize=7, ncol=4)

    plt.tight_layout()
    out_png = wav_file.replace(".wav", "_inspect.png")
    plt.savefig(out_png, dpi=150)
    print(f"Saved plot: {out_png}")
    plt.show()


if __name__ == "__main__":
    if len(sys.argv) != 3:
        print("Usage: python css_inspect.py <wav_file> <n_symbols>")
        sys.exit(1)
    inspect(sys.argv[1], int(sys.argv[2]))
