"""
Acoustic loopback test — plays a chirp through the system speaker and records
the same device's microphone simultaneously, then decodes the recording.

Requires: sounddevice  (`pip install sounddevice`)

Usage:
    python css_acoustic_test.py          # uses defaults
    python css_acoustic_test.py --list   # list audio devices
    python css_acoustic_test.py --device 4   # use device index 4

This simulates what will happen on Android: TX and RX run at the same time,
so the RX picks up the speaker output (possibly with room echo and noise).
"""

import argparse
import numpy as np
import sounddevice as sd
from css_modem import modulate, demodulate, save_wav, FS, N


TEST_SYMBOLS = [0, 1, 63, 64, 127, 42, 7, 100]


def list_devices():
    print(sd.query_devices())


def run_acoustic_test(device_index=None, add_silence_s=0.5):
    print(f"TX symbols: {TEST_SYMBOLS}")
    pcm = modulate(TEST_SYMBOLS)

    # Pad with silence before and after so recording captures the full signal
    silence = np.zeros(int(FS * add_silence_s), dtype=np.float32)
    tx_padded = np.concatenate([silence, pcm, silence])

    print(f"Playing {len(tx_padded)/FS*1000:.0f} ms through speaker + recording mic simultaneously...")

    kwargs = {}
    if device_index is not None:
        kwargs['device'] = device_index

    # Play and record at the same time
    rx_raw = sd.playrec(
        tx_padded,
        samplerate=FS,
        channels=1,
        dtype='float32',
        **kwargs
    )
    sd.wait()   # block until done
    rx = rx_raw[:, 0]   # flatten to 1D

    save_wav("acoustic_tx.wav", pcm)
    save_wav("acoustic_rx.wav", rx)
    print("Saved acoustic_tx.wav and acoustic_rx.wav")

    # Attempt decode
    try:
        decoded = demodulate(rx, len(TEST_SYMBOLS))
        errors  = sum(t != r for t, r in zip(TEST_SYMBOLS, decoded))
        print(f"RX symbols: {decoded}")
        print(f"Symbol errors: {errors}/{len(TEST_SYMBOLS)}")
        if errors == 0:
            print("PASS — acoustic loopback clean")
        else:
            print("FAIL — run: python css_inspect.py acoustic_rx.wav 8  to debug")
    except RuntimeError as e:
        print(f"Decode error: {e}")
        print("Run: python css_inspect.py acoustic_rx.wav 8  to debug")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--list",   action="store_true", help="List audio devices and exit")
    parser.add_argument("--device", type=int, default=None, help="Audio device index")
    args = parser.parse_args()

    if args.list:
        list_devices()
    else:
        run_acoustic_test(device_index=args.device)
