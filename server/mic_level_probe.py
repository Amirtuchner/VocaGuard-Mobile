#!/usr/bin/env python3
"""
One-way-audio probe (2026-12-24, user ...9497, Galaxy S26+): does the user's
voice actually reach Asterisk?

Run by MixMonitor's end-of-recording command for pilot numbers only. Reads the
two per-direction WAVs MixMonitor wrote for the user's SIP leg:
  up   = audio received FROM the user's phone (their mic)
  down = audio sent TO the user's phone (the caller)
Logs loudness numbers only (no audio, no text) and deletes both files.

The app's own diagnostics only prove packets flow (up=28 kbit/s); Opus keeps
sending at that rate even when the mic delivers digital silence. This tells
the two apart.
"""
import array
import math
import os
import sys
import time
import wave

LOG = "/var/log/vocaguard_micprobe.log"
SPEECH_DBFS = -45.0   # a second louder than this counts as "voice present"


def levels(path):
    """Per-second RMS in dBFS for a 16-bit mono WAV, or None if unreadable."""
    try:
        with wave.open(path, "rb") as w:
            rate, width = w.getframerate(), w.getsampwidth()
            if width != 2:
                return None
            raw = w.readframes(w.getnframes())
    except Exception:
        return None
    samples = array.array("h")
    samples.frombytes(raw[: len(raw) // 2 * 2])
    if sys.byteorder == "big":
        samples.byteswap()
    out = []
    for i in range(0, len(samples), rate):
        chunk = samples[i : i + rate]
        if not chunk:
            break
        rms = math.sqrt(sum(s * s for s in chunk) / len(chunk))
        out.append(20 * math.log10(rms / 32768) if rms > 0 else -120.0)
    return out


def summary(name, lv):
    if lv is None:
        return f"{name}=unreadable"
    if not lv:
        return f"{name}=empty"
    s = sorted(lv)
    voiced = sum(1 for x in lv if x > SPEECH_DBFS)
    return (f"{name}: secs={len(lv)} voiced={voiced} max={s[-1]:.0f} "
            f"median={s[len(s) // 2]:.0f} dBFS")


def main():
    if len(sys.argv) < 5:
        return
    up, down, mix, user = sys.argv[1:5]
    time.sleep(1)  # let MixMonitor finish closing the files
    lu, ld = levels(up), levels(down)
    line = (f"{time.strftime('%Y-%m-%d %H:%M:%S')} mic probe user=...{user[-4:]} "
            f"{summary('up(user mic)', lu)} | {summary('down(caller)', ld)}")
    if lu is not None and lu and not any(x > SPEECH_DBFS for x in lu):
        line += "  <-- USER MIC SILENT"
    with open(LOG, "a") as f:
        f.write(line + "\n")
    for p in (up, down, mix):
        try:
            os.remove(p)
        except OSError:
            pass


if __name__ == "__main__":
    main()
