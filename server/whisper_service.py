#!/opt/vocaguard-venv/bin/python3
"""VocaGuard shared Whisper transcription service.

Loads the Whisper model ONCE and serves transcription for every call over a
Unix socket, so scam_detector_bg.py no longer loads a 1.4 GB model per call
(which OOM-capped the box at ~1 concurrent call and added ~2.7s load latency).

Protocol (both directions): 4-byte big-endian length prefix + pickled dict.
  request : {"audio": np.float32 array (16 kHz mono), "language": str|None,
             optional "allowed_languages": [str], "default_language": str}
            (with language=None, detection is limited to allowed_languages and
             falls back to default_language unless another clearly wins)
  response: {"text": str, "language": str|None, "language_probability": float}

Concurrency: WHISPER_WORKERS (env, default 1) bounds simultaneous transcriptions.
Keep it at 1 on the current 2-core CPU (each transcription already uses both
cores); raise it on a bigger CPU / GPU host.
"""
import os, socket, struct, pickle, threading, logging
from faster_whisper import WhisperModel

SOCK_PATH = "/var/lib/asterisk/whisper.sock"  # asterisk-owned dir (service runs as asterisk)
WORKERS = int(os.environ.get("WHISPER_WORKERS", "1"))

logging.basicConfig(level=logging.INFO,
                    format="%(asctime)s whisper_service %(levelname)s %(message)s")
log = logging.getLogger("vocaguard.whisper")

log.info("loading Whisper 'medium' int8 (once)...")
model = WhisperModel("medium", device="cpu", compute_type="int8", local_files_only=True)
log.info("model loaded; workers=%d", WORKERS)
_sem = threading.Semaphore(WORKERS)


def _recvall(sock, n):
    buf = b""
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise ConnectionError("client closed connection")
        buf += chunk
    return buf


def _run(audio, language):
    # beam 2 (was 5): an 8 s chunk took 10.5 s on this 2-core box, so Hebrew
    # text fell ~50 s behind a live call and detection came after hang-up
    # (2026-12-07). beam 2 = 7.1 s, same text in the benchmark.
    return model.transcribe(
        audio, beam_size=2, best_of=1, vad_filter=True,
        vad_parameters=dict(min_silence_duration_ms=1000, speech_pad_ms=400),
        language=language,
    )


def _pick_language(info, allowed, default):
    """Choose among `allowed` languages only, renormalising Whisper's probabilities.
    Falls back to `default` unless another allowed language clearly wins. On short
    8 kHz phone audio Whisper's open-set guess is unreliable (12-07: the first
    Hebrew chunk came back "en" at 0.29 and was wasted)."""
    probs = dict(getattr(info, "all_language_probs", None) or [])
    if not probs:
        return default, 0.0
    sub = {l: probs.get(l, 0.0) for l in allowed}
    total = sum(sub.values()) or 1.0
    best = max(sub, key=sub.get)
    best_p = sub[best] / total
    # Metadata only (no text): lets us tune the thresholds from real calls.
    log.info("lang detect: " + " ".join(f"{l}={sub[l]:.2f}" for l in allowed))
    # Leaving the default needs a near-certain guess: 12-07 Hebrew chunk 1 came back
    # "en" 0.29, and 12-08 a Hebrew test call won as "en" above 0.5.
    if best != default and (best_p < 0.8 or sub[best] < 0.8):
        return default, sub.get(default, 0.0) / total
    return best, best_p


def _transcribe(audio, language, allowed=None, default=None):
    with _sem:
        # transcribe() runs language detection eagerly and decodes lazily, so
        # re-calling with the chosen language wastes only the detection pass.
        segments, info = _run(audio, language)
        lang = info.language
        prob = float(getattr(info, "language_probability", 0.0) or 0.0)
        if language is None and allowed and default:
            lang, prob = _pick_language(info, allowed, default)
            if lang != info.language:
                segments, info = _run(audio, lang)
        text = " ".join(seg.text for seg in segments).strip()
        return {"text": text, "language": lang, "language_probability": prob}


def _handle(conn):
    try:
        n = struct.unpack(">I", _recvall(conn, 4))[0]
        req = pickle.loads(_recvall(conn, n))
        resp = _transcribe(req["audio"], req.get("language"),
                           req.get("allowed_languages"), req.get("default_language"))
    except Exception as e:
        log.warning("handle error: %s", e)
        resp = {"text": "", "language": None, "language_probability": 0.0, "error": str(e)}
    try:
        data = pickle.dumps(resp)
        conn.sendall(struct.pack(">I", len(data)) + data)
    except Exception:
        pass
    finally:
        try:
            conn.close()
        except Exception:
            pass


def main():
    if os.path.exists(SOCK_PATH):
        os.unlink(SOCK_PATH)
    srv = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    srv.bind(SOCK_PATH)
    os.chmod(SOCK_PATH, 0o666)  # allow the asterisk-user bg processes to connect
    srv.listen(64)
    log.info("listening on %s", SOCK_PATH)
    while True:
        conn, _ = srv.accept()
        threading.Thread(target=_handle, args=(conn,), daemon=True).start()


if __name__ == "__main__":
    main()
