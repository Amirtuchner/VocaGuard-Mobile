"""Live (streaming) call transcription via Google Speech-to-Text V2, Chirp 3.

Used by scam_detector_bg.py next to local Whisper. Whisper on this 2-core box runs
slower than realtime for Hebrew (first text 24-32 s into a call, 2026-12-08), so
alerts came ~1 min in; Chirp streams partial text ~5-8 s after speech.

Paid per audio minute ($0.016/min list price), so callers must gate it: unknown
callers only, capped at MAX_AUDIO_S per call, stopped once an alert has fired.
Audio is sent to Google for transcription only (not logged by us).
Any failure just ends the stream; Whisper keeps working as before.
"""
import json
import logging
import queue
import threading

KEY_PATH    = "/opt/vocaguard/secrets/gcp_stt.json"
REGION      = "eu"                 # Chirp 3 iw-IL is offered in "eu" and "us"
MAX_AUDIO_S = 180                  # cost cap per call (first 3 minutes)
SAMPLE_RATE = 8000                 # raw Asterisk slin from the MixMonitor FIFO
_BYTES_PER_S = SAMPLE_RATE * 2
_MAX_REQ_BYTES = 25600             # API limit per audio request

log = logging.getLogger("vocaguard.bg")


class ChirpStream:
    """feed() 8 kHz s16le audio; on_partial(text) / on_final(text) run on the
    stream thread. Call close() at the end of the call."""

    def __init__(self, language, on_partial, on_final):
        self.language = language
        self.on_partial = on_partial
        self.on_final = on_final
        self._q = queue.Queue(maxsize=400)   # ~80 s of 200 ms FIFO reads
        self._stop = threading.Event()
        self.sent_s = 0.0
        self.active = False
        self._thread = threading.Thread(target=self._run, daemon=True)

    def start(self):
        self.active = True
        self._thread.start()

    def feed(self, data: bytes):
        if self.active and not self._stop.is_set():
            try:
                self._q.put_nowait(data)
            except queue.Full:
                pass   # stream is stuck; Whisper still has the audio

    def stop(self):
        """Stop sending audio (cost): the stream finishes its last results."""
        if not self._stop.is_set():
            self._stop.set()
            try:
                self._q.put_nowait(None)
            except queue.Full:
                pass

    def close(self, timeout=10):
        self.stop()
        if self._thread.is_alive():
            self._thread.join(timeout)

    def _requests(self, cs, recognizer, scfg):
        yield cs.StreamingRecognizeRequest(recognizer=recognizer, streaming_config=scfg)
        buf = bytearray()
        while True:
            item = self._q.get()
            if item is None or self._stop.is_set():
                break
            buf.extend(item)
            if len(buf) < 3200:   # send ~200 ms per request
                continue
            chunk = bytes(buf[:_MAX_REQ_BYTES])
            del buf[:len(chunk)]
            self.sent_s += len(chunk) / _BYTES_PER_S
            yield cs.StreamingRecognizeRequest(audio=chunk)
            if self.sent_s >= MAX_AUDIO_S:
                log.info("BG stream: %d s cap reached, stopping", MAX_AUDIO_S)
                break

    def _run(self):
        try:
            from google.oauth2 import service_account
            from google.api_core.client_options import ClientOptions
            from google.cloud.speech_v2 import SpeechClient
            from google.cloud.speech_v2.types import cloud_speech as cs

            with open(KEY_PATH) as fh:
                project = json.load(fh)["project_id"]
            client = SpeechClient(
                credentials=service_account.Credentials.from_service_account_file(KEY_PATH),
                client_options=ClientOptions(api_endpoint=f"{REGION}-speech.googleapis.com"))
            cfg = cs.RecognitionConfig(
                explicit_decoding_config=cs.ExplicitDecodingConfig(
                    encoding=cs.ExplicitDecodingConfig.AudioEncoding.LINEAR16,
                    sample_rate_hertz=SAMPLE_RATE, audio_channel_count=1),
                language_codes=[self.language], model="chirp_3")
            scfg = cs.StreamingRecognitionConfig(
                config=cfg,
                streaming_features=cs.StreamingRecognitionFeatures(interim_results=True))
            recognizer = f"projects/{project}/locations/{REGION}/recognizers/_"
            log.info("BG stream: Chirp 3 %s started", self.language)
            for resp in client.streaming_recognize(
                    requests=self._requests(cs, recognizer, scfg)):
                for r in resp.results:
                    if not r.alternatives:
                        continue
                    text = r.alternatives[0].transcript.strip()
                    if not text:
                        continue
                    (self.on_final if r.is_final else self.on_partial)(text)
        except Exception as e:
            # Type only: exception text could echo request data.
            log.warning("BG stream ended with error: %s", type(e).__name__)
        finally:
            self.active = False
            log.info("BG stream: closed after %.0f s of audio (~$%.3f)",
                     self.sent_s, self.sent_s / 60 * 0.016)
