#!/opt/vocaguard-venv/bin/python3
"""
VocaGuard background scam detector — reads audio from a MixMonitor FIFO.
Called from the vocaguard-user Asterisk context via System() when the
user accepts a call and a SIP bridge is established.
Usage: scam_detector_bg.py <audio_fifo_path> <caller_number> [user_phone] [caller_known]
  user_phone — the original called number (from DIVERSION), used to look up
               the correct FCM token in the multi-tenant user database.
  caller_known — "1" if the caller is in the user's contacts (app build 50+);
               such calls never use paid streaming transcription.
"""
import sys, os, json, logging, audioop, time, sqlite3
from collections import deque
import importlib.util

# ---------------------------------------------------------------------------
# Import shared detection logic from scam_detector.py.
# This also initialises Firebase Admin SDK (module-level code there), which
# is fine since this is a fresh process per call.
# ---------------------------------------------------------------------------
_spec = importlib.util.spec_from_file_location(
    "scam_detector", "/opt/vocaguard/scam_detector.py"
)
_sd = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(_sd)

detect_scam          = _sd.detect_scam
detect_scam_combined = _sd.detect_scam_combined
score_to_confidence  = _sd.score_to_confidence
classify_scam_type   = _sd.classify_scam_type
send_fcm_alert       = _sd.send_fcm_alert

DB_PATH        = "/opt/vocaguard/data/users.db"   # root:asterisk 0660 in a 2770 dir so AGI helpers (asterisk user) can write


def get_fcm_token_for_number(phone_number: str) -> str:
    """FCM token of the user on this call. token_server passes the number as "+972…"
    while users.phone_number is stored digits-only, so match on digits (last 9, like
    notify_incoming). 2026-12-07: the "+" made every lookup miss and fall back to a
    long-dead single-user token file — answered-call scam alerts reached nobody
    (and before that token died, they went to that one phone). No fallback now."""
    digits = "".join(c for c in (phone_number or "") if c.isdigit())
    if len(digits) < 8:
        log.warning("BG: no usable user number — scam alerts can't be delivered")
        return ""
    try:
        conn = sqlite3.connect(DB_PATH, timeout=30)
        rows = conn.execute(
            "SELECT fcm_token FROM users WHERE phone_number LIKE ?", (f"%{digits[-9:]}",)
        ).fetchall()
        conn.close()
        if len(rows) == 1 and rows[0][0]:
            return rows[0][0]
        log.warning(f"BG: user token lookup matched {len(rows)} rows")
    except Exception as e:
        log.warning(f"BG: user token lookup failed: {e}")
    return ""


def _utf8_truncate(text: str, max_bytes: int) -> str:
    """Truncate to at most max_bytes when UTF-8 encoded, without splitting
    a multi-byte character. A char-count slice (text[:N]) is only safe for
    ASCII — Hebrew (and other non-Latin) text takes 2-3 bytes/char, so the
    same N can be 2-3x over an FCM data-payload byte limit."""
    encoded = text.encode("utf-8")
    if len(encoded) <= max_bytes:
        return text
    return encoded[:max_bytes].decode("utf-8", errors="ignore")


CALL_T0 = None   # set when the call audio starts; alert logs say how far into the call


def record_alert_row(user_phone, caller_number, source, scam_type, confidence, reason=None):
    """Alert history for the organization dashboard (org_store.py, 2026-12-14).
    Never blocks or breaks the alert itself: called after the push, errors logged."""
    try:
        spec = importlib.util.spec_from_file_location("org_store", "/opt/vocaguard/org_store.py")
        org_store = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(org_store)
        conn = org_store.connect(DB_PATH, timeout=5)
        try:
            org_store.record_alert(conn, user_phone, caller_number, source, scam_type,
                                   confidence, reason)
        finally:
            conn.close()
    except Exception as e:
        log.warning(f"BG: alert row not recorded: {type(e).__name__}: {e}")


def send_warning_with_token(token: str, scam_type: str, caller_number: str, confidence: float):
    """Amber early warning (2026-12-13): the fast screen (Haiku) is fairly sure but the
    confirmation hasn't come yet. The app shows "be careful"; a scam_alert follows if
    confirmed. App builds before 54 ignore the unknown type."""
    from firebase_admin import messaging as fcm_msg
    if not token:
        return
    try:
        fcm_msg.send(fcm_msg.Message(
            data={"type": "scam_warning", "scam_type": scam_type, "caller_number": caller_number,
                  "confidence": str(confidence)},
            android=fcm_msg.AndroidConfig(priority="high"), token=token))
        into = f" at {time.time() - CALL_T0:.0f}s" if CALL_T0 else ""
        log.info(f"BG early warning sent ({scam_type}){into}")
    except Exception as e:
        log.error(f"BG early warning FCM error: {e}")


def send_fcm_with_token(token: str, keywords, transcript, scam_type,
                        caller_number="", confidence=0.9):
    """Send scam_alert FCM to a specific device token (multi-tenant aware)."""
    from firebase_admin import messaging as fcm_msg
    try:
        if not token:
            log.warning("BG: no FCM token — alert not sent")
            return
        msg = fcm_msg.Message(
            data={
                "type":          "scam_alert",
                "keywords":      ", ".join(keywords),
                "transcript":    _utf8_truncate(transcript, 2000),
                "scam_type":     scam_type,
                "caller_number": caller_number,
                "confidence":    str(confidence),
            },
            android=fcm_msg.AndroidConfig(priority="high"),
            token=token,
        )
        fcm_msg.send(msg)
        into = f" at {time.time() - CALL_T0:.0f}s" if CALL_T0 else ""
        log.info(f"BG FCM sent ({scam_type}) to token ...{token[-10:]}{into}")
    except Exception as e:
        log.error(f"BG FCM error: {e}")

import numpy as np
from vosk import Model, KaldiRecognizer
import socket, struct, pickle

# Whisper runs as a shared, always-loaded service (vocaguard-whisper.service)
# reached over this Unix socket. We no longer load a 1.4 GB model per call —
# that OOM-capped the box at ~1 concurrent call and added ~2.7s load latency.
WHISPER_SOCK = "/var/lib/asterisk/whisper.sock"


def _recvall(sock, n):
    buf = b""
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise ConnectionError("whisper service closed connection")
        buf += chunk
    return buf


def _whisper_rpc(audio_np, language, hint=None, timeout=120):
    """Send one audio chunk to the shared Whisper service; returns
    {'text','language','language_probability'}. Raises on connection failure.
    hint: optional (allowed_languages, default_language) used while language is None."""
    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    s.settimeout(timeout)
    try:
        s.connect(WHISPER_SOCK)
        payload = {"audio": audio_np, "language": language}
        if hint:
            payload["allowed_languages"], payload["default_language"] = hint
        req = pickle.dumps(payload)
        s.sendall(struct.pack(">I", len(req)) + req)
        n = struct.unpack(">I", _recvall(s, 4))[0]
        return pickle.loads(_recvall(s, n))
    finally:
        s.close()

# ---------------------------------------------------------------------------
# LLM judge (vocaguard-judge.service, 2026-12-03). Runs next to the keyword
# engine, ONLY for user numbers listed in JUDGE_NUMBERS_FILE: sending call text
# to an external API needs a privacy-policy update before it can be enabled for
# everyone. Any failure here just leaves the keyword engine working alone.
# ---------------------------------------------------------------------------
JUDGE_SOCK         = "/var/lib/asterisk/judge.sock"
JUDGE_NUMBERS_FILE = "/opt/vocaguard/llm_judge_numbers.txt"
JUDGE_EVERY_S      = 16   # fallback cadence; normally runs as soon as a Whisper chunk lands
JUDGE_LONG_WINDOW_S = 300
JUDGE_MIN_CHARS    = 40

# Israeli users: calls are Hebrew, Russian, Arabic or English. Limiting Whisper's
# language detection to these (Hebrew unless another clearly wins) stops the first
# chunk being wasted on a wrong guess (12-07: Hebrew chunk 1 detected as "en" 0.29).
IL_LANGUAGE_HINT = (["he", "ru", "ar", "en"], "he")
# Live-stream (Chirp 3) language per app language; all verified in REGION "eu" 2026-12-13.
CHIRP_LANGUAGE = {"he": "iw-IL", "ru": "ru-RU", "ar": "ar-IL", "en": "en-US"}


def get_user_language(phone_number: str) -> str:
    """The language the user picked in the app (users.language: he/ru/ar/en), or ""."""
    digits = "".join(c for c in (phone_number or "") if c.isdigit())
    if len(digits) < 8:
        return ""
    try:
        conn = sqlite3.connect(DB_PATH, timeout=30)
        rows = conn.execute("SELECT language FROM users WHERE phone_number LIKE ?",
                            (f"%{digits[-9:]}",)).fetchall()
        conn.close()
        if len(rows) == 1 and rows[0][0] in CHIRP_LANGUAGE:
            return rows[0][0]
    except Exception as e:
        log.warning(f"BG: user language lookup failed: {e}")
    return ""


def is_israeli_number(number: str) -> bool:
    """+972…/972…, local 0XXXXXXXXX, or 9 digits without the leading 0 (DIDWW)."""
    d = "".join(c for c in (number or "") if c.isdigit())
    return (d.startswith("972") and len(d) >= 11) or            (d.startswith("0") and len(d) == 10 and not d.startswith("00")) or            (len(d) == 9 and d[0] in "23456789")


def _number_listed(path: str, user_phone: str) -> bool:
    """A line "*" lists every user (2026-12-08 rollout to all users). Otherwise
    user_phone may lack the country code (DIDWW), so compare the last 9 digits."""
    try:
        with open(path) as fh:
            lines = [line.strip() for line in fh]
    except OSError:
        return False
    if "*" in lines:
        return True
    digits = "".join(c for c in (user_phone or "") if c.isdigit())
    if len(digits) < 7:
        return False
    listed = ["".join(c for c in line if c.isdigit()) for line in lines]
    return any(n and n[-9:] == digits[-9:] for n in listed)


def judge_enabled_for(user_phone: str) -> bool:
    return os.path.exists(JUDGE_SOCK) and _number_listed(JUDGE_NUMBERS_FILE, user_phone)


# Live Chirp 3 transcription (streaming_stt.py, 2026-12-08). Paid per minute and
# sends call audio to Google, so it is limited to: user numbers listed in
# STREAM_NUMBERS_FILE, Israeli users, callers NOT in the user's contacts (app
# build 50+ reports this; older builds count as unknown). Privacy-policy update
# needed before listing everyone.
STREAM_NUMBERS_FILE = "/opt/vocaguard/streaming_stt_numbers.txt"


def _load_streaming_stt():
    try:
        spec = importlib.util.spec_from_file_location(
            "streaming_stt", "/opt/vocaguard/streaming_stt.py")
        mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mod)
        return mod if os.path.exists(mod.KEY_PATH) else None
    except Exception as e:
        log.warning(f"BG: streaming STT unavailable: {type(e).__name__}")
        return None


def _judge_rpc(short_text: str, long_text: str, timeout=45, labelled=False, context=""):
    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    s.settimeout(timeout)
    try:
        s.connect(JUDGE_SOCK)
        data = json.dumps({"short": short_text, "long": long_text, "labelled": labelled,
                           "context": context}, ensure_ascii=False).encode("utf-8")
        s.sendall(struct.pack(">I", len(data)) + data)
        n = struct.unpack(">I", _recvall(s, 4))[0]
        return json.loads(_recvall(s, n).decode("utf-8"))
    finally:
        s.close()


# 2026-12-13 detection upgrades (measured on ml_training/llm_judge/bench.py first):
JUDGE_CONTEXT   = True    # tell the judge what we know about the caller (hidden, contacts, spread...)
EARLY_WARNING_AT = 0.0    # >0: Haiku alone at least this sure -> amber "be careful" push (scam_warning)
# Stereo (dialplan MixMonitor option D, detector arg 5 = "stereo"): one channel per
# side. LEFT = audio read from the user's channel (the USER), RIGHT = audio written
# to it (the CALLER) — confirmed per call by the per-side loudness log line.
STEREO_USER_IS_LEFT = True


def caller_context(caller_number: str, caller_known: bool) -> str:
    """Facts about the caller for the judge (no transcript). Best-effort."""
    facts = ["The caller IS in the user's contacts." if caller_known
             else "The caller is not in the user's contacts."]
    d = "".join(c for c in (caller_number or "") if c.isdigit())
    if len(d) < 7:
        facts.append("The caller's number is hidden.")
    elif not (d.startswith("972") or d.startswith("0")):
        facts.append("The call comes from an international number (+" + d[:3] + "...).")
    try:
        import hmac, hashlib
        key = open("/opt/vocaguard/verify_hmac.key", "rb").read().strip()
        ch = hmac.new(key, f"caller|{d[-9:]}".encode(), hashlib.sha256).hexdigest()[:24]
        conn = sqlite3.connect(DB_PATH, timeout=10)
        n = conn.execute("SELECT COUNT(*) FROM caller_spread WHERE caller_hash=? AND ts > ?",
                         (ch, time.time() - 86400)).fetchone()[0] if len(d) >= 7 else 0
        listed = conn.execute("SELECT 1 FROM community_blocklist WHERE phone_number LIKE ?",
                              (f"%{d[-9:]}",)).fetchone() if len(d) >= 7 else None
        conn.close()
        if n >= 3:
            facts.append(f"This number called {n} different VocaGuard users in the last 24 hours.")
        if listed:
            facts.append("This number is on VocaGuard's community scam list.")
    except Exception:
        pass
    return " ".join(facts)


MODEL_PATH_EN       = "/opt/vocaguard/model-en"
SAMPLE_RATE         = 16000
WHISPER_CHUNK_BYTES   = 16000 * 2 * 8   # 8-second chunks at 16 kHz — more context = better accuracy; ~8-10s detection latency
WHISPER_OVERLAP_BYTES = 16000           # 0.5s carried into the next chunk so a word on the boundary isn't lost
WINDOW_SECONDS      = 90

logging.basicConfig(
    filename="/var/log/vocaguard_agi.log",
    level=logging.INFO,
    format="%(asctime)s %(levelname)s %(message)s"
)
log = logging.getLogger("vocaguard.bg")

# ---------------------------------------------------------------------------
# Main
# ---------------------------------------------------------------------------

def main():
    if len(sys.argv) < 3:
        log.error("Usage: scam_detector_bg.py <audio_fifo> <caller_number> [user_phone]")
        sys.exit(1)

    audio_path    = sys.argv[1]
    caller_number = sys.argv[2]
    user_phone    = sys.argv[3] if len(sys.argv) > 3 else ""
    caller_known  = len(sys.argv) > 4 and sys.argv[4] == "1"
    stereo        = len(sys.argv) > 5 and sys.argv[5] == "stereo"
    fcm_token     = get_fcm_token_for_number(user_phone)

    log.info(f"BG detector started: fifo={audio_path} caller={caller_number} user={user_phone} "
             f"caller_known={caller_known}")

    # Open FIFO in a background thread so Vosk/Whisper model loading runs in
    # parallel.  Without this, model loading (~40s) blocks MixMonitor's write(),
    # starving Asterisk's audio pipeline and causing poor call quality + RTP
    # timeouts that drop the bridge.
    import threading
    fifo_holder = [None]
    fifo_ready  = threading.Event()

    def _open_fifo():
        try:
            fifo_holder[0] = open(audio_path, "rb")
        except Exception as e:
            log.error(f"BG: FIFO open error: {e}")
        finally:
            fifo_ready.set()

    threading.Thread(target=_open_fifo, daemon=True).start()

    try:
        rec_en = KaldiRecognizer(Model(MODEL_PATH_EN), SAMPLE_RATE)
        log.info("BG: Vosk model loaded")
    except Exception as e:
        log.error(f"BG: Vosk load error: {e}")
        return

    # Whisper runs in the shared vocaguard-whisper.service (model loaded once);
    # here we just confirm the socket exists. No per-call model load → flat RAM
    # no matter how many calls are concurrent (the service serializes/parallelizes
    # transcription itself).
    whisper_available = os.path.exists(WHISPER_SOCK)
    if whisper_available:
        log.info("BG: using shared Whisper service at %s", WHISPER_SOCK)
    else:
        log.warning("BG: Whisper service socket %s missing — multilingual detection degraded", WHISPER_SOCK)

    fifo_ready.wait(timeout=300)
    if fifo_holder[0] is None:
        log.error("BG: FIFO never connected — aborting")
        return

    alerted        = False
    alert_lock     = threading.Lock()   # keyword path and LLM judge thread both alert
    resample_state = None
    whisper_buf    = bytearray()
    transcript_win  = deque()   # entries: (timestamp, text, source)  source: "vosk" | "whisper"
    transcript_long = deque()   # same, kept JUDGE_LONG_WINDOW_S for the LLM judge
    text_seq       = [0]        # bumps on every new piece of text
    # transcript_disp: combined Vosk+Whisper text for scam detection (max recall)
    transcript_disp = ""
    # whisper_transcript: Whisper-only text for the user-facing history (accuracy)
    whisper_transcript = ""

    # Language gating: the Vosk model is English-only, so on a Hebrew/Russian/
    # Arabic call it hallucinates fluent-looking English garbage — which then
    # feeds the keyword detector (2026-07-27: a Hebrew job interview fired a
    # "BANK_FRAUD" alert because Vosk invented "one hundred thousand").
    # Whisper auto-detects the language per chunk; after two non-English chunks
    # we conclude the call is non-English and exclude Vosk text from detection.
    # Whisper's own (correctly-transcribed, language-aware) text still feeds it.
    non_english_chunks = 0
    call_is_non_english = False
    # Once Whisper confidently detects the call's language we lock it and pass it
    # to every subsequent chunk — per-chunk auto-detect on short 8kHz telephony
    # audio mis-fires (it has guessed Swedish on Hebrew/English calls), garbling output.
    locked_language = None
    # The user's app language (2026-12-13) is the call's default language: Whisper
    # falls back to it, and the live stream transcribes in it.
    user_lang = get_user_language(user_phone)
    if is_israeli_number(user_phone):
        lang_hint = (IL_LANGUAGE_HINT[0], user_lang or IL_LANGUAGE_HINT[1])
    elif user_lang and user_lang != "en":
        lang_hint = ([user_lang, "en"], user_lang)
    else:
        lang_hint = None
    lang_votes = []   # per-chunk detected language (hinted calls), see lock rule
    if lang_hint:
        log.info(f"BG: language detection limited to {'/'.join(lang_hint[0])} "
                 f"(default {lang_hint[1]}, app language={user_lang or 'unknown'})")

    # No timeout alert — let the detector analyse the full call.
    # A blanket 20s fallback caused false positives on every legitimate call.

    # Live stream state. While the stream is producing text, detection uses ONLY
    # stream text (+ its current partial): Whisper/Vosk cover the same speech later
    # or worse, and counting it twice would inflate keyword scores.
    stream_live    = [False]
    stream_partial = [""]
    stream         = None   # ChirpStream when live transcription is on (set below)
    # Stereo calls: the stream above hears only the CALLER; this one only the USER.
    user_stream    = None
    user_partial   = [""]
    judge_ctx      = caller_context(caller_number, caller_known) if JUDGE_CONTEXT else ""
    early_sent     = [False]

    def add_text(text, label):
        nonlocal transcript_disp, whisper_transcript
        source = ("stream" if label.startswith("GS") else "stream_user" if label.startswith("GU")
                  else "whisper" if "ML" in label else "vosk")
        transcript_win.append((time.monotonic(), text, source))
        transcript_long.append((time.monotonic(), text, source))
        text_seq[0] += 1
        transcript_disp += " " + text
        if source == "whisper":
            whisper_transcript += " " + text
        # No call text in server logs (privacy policy: transcripts never stored on the server). Metadata only.
        log.info(f"BG STT-{label}: {len(text)} chars")

    def get_window_text():
        now = time.monotonic()
        while transcript_win and now - transcript_win[0][0] > WINDOW_SECONDS:
            transcript_win.popleft()
        return _join(transcript_win)

    def _join(entries):
        # stream.active turns False on the 3-min cap or an error → Whisper again.
        if stream_live[0] and stream is not None and stream.active:
            return " ".join([t for _, t, source in entries if source == "stream"]
                            + [stream_partial[0]]).strip()
        return " ".join(
            t for _, t, source in entries
            if not (call_is_non_english and source == "vosk")
        )

    def _join_labelled(entries):
        """CALLER:/USER: lines from the two side streams (stereo calls), else None."""
        if not (user_stream is not None and stream_live[0] and stream is not None and stream.active):
            return None
        lines = [("CALLER: " if s == "stream" else "USER: ") + t
                 for _, t, s in entries if s in ("stream", "stream_user")]
        if stream_partial[0]:
            lines.append("CALLER: " + stream_partial[0])
        if user_partial[0]:
            lines.append("USER: " + user_partial[0])
        return "\n".join(lines).strip()

    def get_long_text():
        now = time.monotonic()
        while transcript_long and now - transcript_long[0][0] > JUDGE_LONG_WINDOW_S:
            transcript_long.popleft()
        return _join(transcript_long)

    def claim_alert() -> bool:
        """True for exactly one caller: the first path to detect the scam."""
        nonlocal alerted
        with alert_lock:
            if alerted:
                return False
            alerted = True
        if stream is not None:
            stream.stop()   # alert sent: stop paying for transcription
        return True

    def check_and_alert(label):
        if alerted:
            return
        is_scam, all_signals, total_score, mode = detect_scam_combined(get_window_text())
        if is_scam and claim_alert():
            conf = score_to_confidence(total_score)
            scam_type = classify_scam_type(all_signals, transcript_disp)
            log.warning(f"BG SCAM ({label}): {scam_type} mode={mode} score={total_score} signals={all_signals}")
            send_fcm_with_token(fcm_token, all_signals, transcript_disp.strip(),
                                scam_type, caller_number, conf)
            record_alert_row(user_phone, caller_number, f"keywords-{label}", scam_type, conf,
                             all_signals)

    # LLM judge thread (allow-listed users only): every JUDGE_EVERY_S, if new
    # text arrived, ask vocaguard-judge about the last 90 s (Haiku) / 300 s (Opus).
    call_done = threading.Event()
    use_judge = judge_enabled_for(user_phone)
    log.info(f"BG: LLM judge {'ON' if use_judge else 'off'} for this call")

    judge_seen = [0]   # text_seq value at the last judge check
    judge_wake = threading.Event()   # set when a Whisper chunk lands

    def judge_check(label) -> None:
        """One LLM judge check if new text arrived since the last one."""
        if alerted or text_seq[0] == judge_seen[0]:
            return
        judge_seen[0] = text_seq[0]
        short_text = get_window_text()
        long_text = get_long_text()
        # Stereo: the judge reads who said what (keywords keep caller-only text).
        lab_short = _join_labelled(transcript_win)
        labelled = lab_short is not None
        if labelled:
            short_text, long_text = lab_short, _join_labelled(transcript_long) or lab_short
        if len(short_text) < JUDGE_MIN_CHARS:
            return
        try:
            r = _judge_rpc(short_text, long_text, labelled=labelled, context=judge_ctx)
        except Exception as e:
            log.warning(f"BG LLM judge unavailable: {type(e).__name__}")
            return
        # Scores only — never transcript text or evidence quotes in logs.
        log.info(f"BG LLM judge ({label}): alert={r.get('alert')} type={r.get('raw_type')} "
                 f"haiku={r.get('haiku')} opus={r.get('opus')} err={r.get('error')}")
        h_conf = (r.get("haiku") or {}).get("conf", 0.0) or 0.0
        if (EARLY_WARNING_AT > 0 and not r.get("alert") and not early_sent[0]
                and h_conf >= EARLY_WARNING_AT):
            # Two-stage alert: amber "be careful" now, red alert when Opus confirms.
            early_sent[0] = True
            send_warning_with_token(fcm_token, (r.get("haiku") or {}).get("type", "UNKNOWN"),
                                    caller_number, h_conf)
        if r.get("alert") and claim_alert():
            log.warning(f"BG SCAM (llm-judge {label}): {r.get('scam_type')} conf={r.get('confidence')}")
            send_fcm_with_token(fcm_token, r.get("evidence") or ["AI check"],
                                transcript_disp.strip(), r.get("scam_type", "UNKNOWN"),
                                caller_number, r.get("confidence", 0.9))
            record_alert_row(user_phone, caller_number, "llm-judge", r.get("scam_type", "UNKNOWN"),
                             r.get("confidence", 0.9), r.get("evidence"))

    def _judge_worker():
        # Check as soon as each Whisper chunk arrives (it was a fixed 16 s timer,
        # adding up to 16 s to every alert); the timer remains for Vosk-only text.
        while not call_done.is_set():
            judge_wake.wait(JUDGE_EVERY_S)
            judge_wake.clear()
            if alerted or call_done.is_set():
                return
            judge_check("live")

    judge_thread = None
    if use_judge:
        judge_thread = threading.Thread(target=_judge_worker, daemon=True)
        judge_thread.start()

    if lang_hint and not caller_known and _number_listed(STREAM_NUMBERS_FILE, user_phone):
        _stt = _load_streaming_stt()
        if _stt:
            last_wake_len = [0]

            def _on_partial(text):
                stream_partial[0] = text
                stream_live[0] = True
                text_seq[0] += 1
                # Judge again once the partial has grown by a phrase or so.
                if len(text) - last_wake_len[0] >= 25:
                    last_wake_len[0] = len(text)
                    judge_wake.set()

            def _on_final(text):
                stream_partial[0] = ""
                last_wake_len[0] = 0
                stream_live[0] = True
                add_text(text, f"GS({lang_hint[1]})")
                check_and_alert("stream")
                judge_wake.set()

            stream = _stt.ChirpStream(CHIRP_LANGUAGE.get(lang_hint[1], "iw-IL"),
                                      _on_partial, _on_final)
            stream.start()
            if stereo:
                def _on_user_partial(text):
                    user_partial[0] = text
                    text_seq[0] += 1

                def _on_user_final(text):
                    user_partial[0] = ""
                    add_text(text, f"GU({lang_hint[1]})")
                    judge_wake.set()

                user_stream = _stt.ChirpStream(CHIRP_LANGUAGE.get(lang_hint[1], "iw-IL"),
                                               _on_user_partial, _on_user_final)
                user_stream.start()
    log.info(f"BG: live stream {'ON' if stream else 'off'}{' (2 sides)' if user_stream else ''} "
             f"stereo={stereo} context={'on' if judge_ctx else 'off'} for this call "
             f"(il={bool(lang_hint)} caller_known={caller_known})")

    # Run Whisper in a background thread so it never blocks the FIFO read loop.
    # Without this, transcribing a 4s chunk takes several seconds on CPU, the
    # FIFO buffer fills up, MixMonitor's write() stalls, and Asterisk pauses
    # the audio pipeline — causing brief disconnections the user can hear.
    import queue as _queue
    # Buffer up to 8 chunks (~80s of audio, ~2.5 MB) so transcription that
    # momentarily falls behind real-time catches up instead of losing text.
    whisper_q = _queue.Queue(maxsize=8)

    def _whisper_worker():
        nonlocal non_english_chunks, call_is_non_english, locked_language
        while True:
            item = whisper_q.get()
            if item is None:
                break
            buf_bytes = item
            try:
                audio_np = (
                    np.frombuffer(buf_bytes, dtype=np.int16)
                      .astype(np.float32) / 32768.0
                )
                # language=locked_language once locked (else auto-detect). Gentler
                # VAD padding (speech_pad_ms) so word edges aren't clipped.
                resp = _whisper_rpc(audio_np, locked_language, lang_hint)
                info_lang = resp.get("language")
                info_prob = resp.get("language_probability", 0.0) or 0.0
                text = (resp.get("text") or "").strip()
                # Lock only on chunks that produced text: 12-08 a silent chunk locked
                # a Hebrew call to "en" (Whisper guesses confidently on silence).
                # With a language hint (IL users) the same language must win two
                # text chunks in a row, so one bad guess can't lock the whole call.
                if locked_language is None and info_lang and text:
                    if lang_hint:
                        lang_votes.append(info_lang)
                        if len(lang_votes) >= 2 and lang_votes[-1] == lang_votes[-2]:
                            locked_language = info_lang
                    elif info_prob >= 0.7:
                        locked_language = info_lang
                    if locked_language:
                        log.info(f"BG: locked transcription language = {locked_language}")
                lang = locked_language or info_lang
                if text:
                    if lang and lang != "en":
                        non_english_chunks += 1
                        if non_english_chunks >= 2 and not call_is_non_english:
                            call_is_non_english = True
                            log.info(f"BG: call language is '{lang}' — "
                                     "excluding English-Vosk garbage from detection")
                    add_text(text, f"ML({lang})")
                    check_and_alert("whisper-ml")
                    judge_wake.set()
            except Exception as e:
                log.warning(f"BG Whisper thread error: {e}")
            finally:
                whisper_q.task_done()

    if whisper_available:
        _wt = threading.Thread(target=_whisper_worker, daemon=True)
        _wt.start()

    try:
        audio_file = fifo_holder[0]
        # Enlarge pipe buffer to 1 MB so MixMonitor never stalls even if
        # Vosk is briefly busy — Linux default is only 64 KB.
        try:
            import fcntl
            fcntl.fcntl(audio_file.fileno(), 1031, 1024 * 1024)
        except Exception:
            pass
        with audio_file:
            global CALL_T0
            CALL_T0 = time.time()
            stereo_rest, side_rms_log = b"", [0]
            log.info("BG: FIFO connected, analysis running")
            while True:
                data = audio_file.read(3200)
                if not data:
                    log.info("BG: audio stream ended")
                    break

                if stereo:
                    # Interleaved 16-bit L/R frames: keep whole frames only.
                    data = stereo_rest + data
                    cut = len(data) - len(data) % 4
                    data, stereo_rest = data[:cut], data[cut:]
                    if not data:
                        continue
                    left = audioop.tomono(data, 2, 1, 0)
                    right = audioop.tomono(data, 2, 0, 1)
                    user_pcm, caller_pcm = (left, right) if STEREO_USER_IS_LEFT else (right, left)
                    if side_rms_log[0] < 3 and CALL_T0 and time.time() - CALL_T0 > 5 * (side_rms_log[0] + 1):
                        side_rms_log[0] += 1   # loudness only: confirms which side is which
                        log.info(f"BG stereo loudness user={audioop.rms(user_pcm, 2)} caller={audioop.rms(caller_pcm, 2)}")
                    if stream is not None:
                        stream.feed(caller_pcm)
                    if user_stream is not None:
                        user_stream.feed(user_pcm)
                    data = audioop.add(user_pcm, caller_pcm, 2)   # mono mix for Vosk/Whisper as before
                elif stream is not None:
                    stream.feed(data)

                # Upsample 8 kHz → 16 kHz for Vosk/Whisper
                resampled, resample_state = audioop.ratecv(
                    data, 2, 1, 8000, 16000, resample_state
                )

                if rec_en.AcceptWaveform(resampled):
                    text = json.loads(rec_en.Result()).get("text", "").strip()
                    if text:
                        add_text(text, "EN")
                        check_and_alert("vosk-en")
                else:
                    # Check partial result mid-utterance — fires before silence.
                    # Skipped on non-English calls: the partial is Vosk-EN output,
                    # which is hallucinated garbage for Hebrew/Russian/Arabic audio.
                    partial = "" if call_is_non_english else \
                        json.loads(rec_en.PartialResult()).get("partial", "").strip()
                    if partial and len(partial.split()) >= 4:
                        is_scam, all_signals, total_score, mode = detect_scam_combined(
                            partial + " " + get_window_text()
                        )
                        if is_scam and claim_alert():
                            conf = score_to_confidence(total_score)
                            scam_type = classify_scam_type(all_signals, partial + " " + get_window_text())
                            log.warning(f"BG SCAM (vosk-partial): {scam_type} mode={mode} score={total_score}")
                            send_fcm_with_token(fcm_token, all_signals, partial,
                                                scam_type, caller_number, conf)
                            record_alert_row(user_phone, caller_number, "keywords-vosk-partial",
                                             scam_type, conf, all_signals)

                whisper_buf.extend(resampled)
                if len(whisper_buf) >= WHISPER_CHUNK_BYTES:
                    if whisper_available:
                        try:
                            whisper_q.put_nowait(bytes(whisper_buf))
                        except _queue.Full:
                            log.warning("BG: Whisper queue full — dropping chunk (transcript will have a gap)")
                    # Keep the last 0.5s as overlap into the next chunk so a word
                    # straddling the boundary isn't dropped (e.g. "safe account").
                    del whisper_buf[:-WHISPER_OVERLAP_BYTES]

    except Exception as e:
        log.info(f"BG audio closed: {e}")

    call_done.set()   # stops the LLM judge thread
    judge_wake.set()
    if user_stream is not None:
        user_stream.close()
    if stream is not None:
        stream.close()            # flush last results (≤10 s)
        stream_live[0] = False    # Whisper's full text is the reference from here

    # Final flush
    final_en = json.loads(rec_en.FinalResult()).get("text", "").strip()
    if final_en:
        add_text(final_en, "EN-final")

    if whisper_available:
        # Route the tail audio through the same worker queue so text stays in
        # call order, then drain the queue completely before sending the
        # transcript — otherwise in-flight chunks are silently lost.
        if whisper_buf:
            whisper_q.put(bytes(whisper_buf))
        whisper_q.put(None)  # sentinel: worker exits after draining
        _wt.join(timeout=300)
        if _wt.is_alive():
            log.warning("BG: Whisper worker still busy after 300s — transcript may be incomplete")

    check_and_alert("final")
    # Whisper runs ~20 s behind the audio, so the end of the call is often
    # transcribed only after hang-up: give the judge one last look at it.
    if use_judge:
        if judge_thread:
            judge_thread.join(timeout=60)
        judge_check("final")

    # Send the Whisper-only transcript to the app for accurate history display.
    # Vosk is kept for real-time scam detection but excluded from user-facing text.
    final_transcript = whisper_transcript.strip() or transcript_disp.strip()
    log.info(f"BG call ended. whisper_chars={len(whisper_transcript.strip())} "
             f"full_chars={len(transcript_disp.strip())}")
    if final_transcript and fcm_token:
        try:
            from firebase_admin import messaging as fcm_msg
            # FCM data messages have a 4 KB limit on the whole data payload.
            # Truncate by UTF-8 byte length (not char count) — Hebrew text
            # runs 2-3 bytes/char, so a char-based cap silently blew past
            # 4 KB on long Hebrew calls and Firebase rejected the send
            # outright, leaving History with no transcript at all.
            trunc = _utf8_truncate(final_transcript, 3000)
            msg = fcm_msg.Message(
                data={
                    "type":          "call_transcript",
                    "caller_number": caller_number,
                    "transcript":    trunc,
                    # App: no alert on this call → "✓ checked, no scam signs" + "It was a scam".
                    "alerted":       "1" if alerted else "0",
                },
                android=fcm_msg.AndroidConfig(priority="high"),
                token=fcm_token,
            )
            fcm_msg.send(msg)
            log.info(f"BG transcript sent to app ({len(trunc)} chars)")
        except Exception as e:
            log.warning(f"BG transcript FCM error: {e}")

    try:
        os.unlink(audio_path)
    except Exception:
        pass


if __name__ == "__main__":
    main()
