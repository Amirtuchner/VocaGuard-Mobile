#!/usr/bin/env python3
"""
Mic-level check: does the user's voice actually reach Asterisk?

Started 2026-12-24 as a pilot for user ...9497 (Galaxy S26+, callers couldn't
hear him). Since 2026-12-28 it runs on EVERY answered call and on every in-app
sound test (the vg-sound-test echo extension).

Run by MixMonitor's end-of-recording command. Reads the two per-direction WAVs
MixMonitor wrote for the user's SIP leg:
  up   = audio received FROM the user's phone (their mic, BEFORE the AGC boost)
  down = audio sent TO the user's phone (the caller, or the echo in a test)
Logs loudness numbers only (no audio, no text) and deletes the files.

If the user's side was silent or very quiet, the admin gets an SMS, so a phone
that callers can't hear is noticed on its first call, not when the user leaves.

argv: up.wav down.wav mix.wav <user> [call|test]
  <user> = phone digits (calls) or the SIP endpoint, e.g. vocaguard_1041 (tests)
"""
import array
import json
import math
import os
import sqlite3
import sys
import time
import wave

LOG = "/var/log/vocaguard_micprobe.log"
DB = "/opt/vocaguard/data/users.db"
ALERT_STATE = "/opt/vocaguard/data/micprobe_alerts.json"
ADMIN_PHONE_FILE = "/opt/vocaguard/admin_phone.txt"

SPEECH_DBFS = -45.0      # a second louder than this counts as "voice present"
QUIET_MAX_DBFS = -35.0   # loudest second below this = callers barely hear the user
MIN_CALL_SECS = 8        # shorter calls: the user may simply not have spoken yet
MIN_TEST_SECS = 4
CALL_ALERT_COOLDOWN = 6 * 3600   # per user, so one bad phone doesn't flood the admin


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


def verdict(lu, kind):
    """'SILENT', 'QUIET' or '' for the user's side."""
    if not lu or len(lu) < (MIN_TEST_SECS if kind == "test" else MIN_CALL_SECS):
        return ""
    if not any(x > SPEECH_DBFS for x in lu):
        return "SILENT"
    if max(lu) < QUIET_MAX_DBFS:
        return "QUIET"
    return ""


def phone_for(user):
    """Phone digits for a SIP endpoint name; digits pass through."""
    if user.isdigit():
        return user
    try:
        c = sqlite3.connect(f"file:{DB}?mode=ro", uri=True, timeout=5)
        ext = user.replace("vocaguard_", "")
        row = c.execute(
            "select phone_number from users where sip_extension in (?, ?)",
            (user, ext)).fetchone()
        c.close()
        return row[0] if row else user
    except Exception:
        return user


def should_alert(phone, kind):
    if kind == "test":
        return True
    try:
        with open(ALERT_STATE) as f:
            state = json.load(f)
    except Exception:
        state = {}
    now = time.time()
    if now - state.get(phone, 0) < CALL_ALERT_COOLDOWN:
        return False
    state[phone] = now
    try:
        with open(ALERT_STATE, "w") as f:
            json.dump(state, f)
    except Exception:
        pass
    return True


def alert_admin(phone, kind, problem, lu):
    try:
        with open(ADMIN_PHONE_FILE) as f:
            admin = f.read().strip()
        if not admin:
            return
        sys.path.insert(0, "/opt/vocaguard")
        import sms_sender
        what = "sound test" if kind == "test" else "call"
        how = ("no voice at all" if problem == "SILENT"
               else f"very quiet (loudest {max(lu):.0f} dBFS)")
        body = (f"VocaGuard: user {phone} - {what} of {len(lu)}s, the user's side was "
                f"{how}. The caller may not have heard them. "
                f"Log: /var/log/vocaguard_micprobe.log")
        sms_sender.send(admin, body)
    except Exception as e:
        with open(LOG, "a") as f:
            f.write(f"{time.strftime('%Y-%m-%d %H:%M:%S')} alert SMS failed: {e}\n")


def main():
    if len(sys.argv) < 5:
        return
    up, down, mix, user = sys.argv[1:5]
    kind = sys.argv[5] if len(sys.argv) > 5 and sys.argv[5] == "test" else "call"
    time.sleep(1)  # let MixMonitor finish closing the files
    lu, ld = levels(up), levels(down)
    phone = phone_for(user)
    label = "sound test" if kind == "test" else "mic probe"
    other = "down(echo)" if kind == "test" else "down(caller)"
    line = (f"{time.strftime('%Y-%m-%d %H:%M:%S')} {label} user=...{phone[-4:]} "
            f"{summary('up(user mic)', lu)} | {summary(other, ld)}")
    problem = verdict(lu, kind)
    if problem:
        line += f"  <-- USER MIC {problem}"
    with open(LOG, "a") as f:
        f.write(line + "\n")
    for p in (up, down, mix):
        try:
            os.remove(p)
        except OSError:
            pass
    if problem and should_alert(phone, kind):
        alert_admin(phone, kind, problem, lu)


if __name__ == "__main__":
    main()
