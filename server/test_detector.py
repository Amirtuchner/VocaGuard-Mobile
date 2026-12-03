#!/opt/vocaguard-venv/bin/python3
"""
End-to-end test for scam_detector.py.

Creates a fake EAGI environment:
  - stdin  → AGI handshake variables
  - fd 3   → 8 kHz mono SLIN PCM synthesised by espeak-ng

Usage:
  python3 test_detector.py [--lang en|he] [--script "...text..."] [--legit]

Exit code: 0 = scam detected (expected), 1 = no detection (failure for scam tests),
           2 = subprocess error
"""
import argparse, asyncio, os, subprocess, sys, tempfile, threading, time

DETECTOR = "/opt/vocaguard/scam_detector.py"
LOG      = "/var/log/vocaguard_agi.log"

SCAM_SCRIPTS = {
    "en": (
        "This is Microsoft tech support. Your computer has a virus. "
        "We need remote access via TeamViewer immediately. "
        "You must send a wire transfer to a safe account or face legal action."
    ),
    "he": (
        # Hebrew scam: arrest + crypto transfer.
        # Uses loan-words (ביטקוין, anydesk) and brand-names that Whisper
        # transcribes correctly even at 2-second chunk boundaries.
        "שלום, יש לך תיק פלילי פתוח. "
        "אתה חייב להעביר ביטקוין מיד, אחרת תיעצר. "
        "הורד את האפליקציה anydesk עכשיו."
    ),
    "legit_en": "Hi, I wanted to confirm your appointment tomorrow at 3pm. Please call us back if you need to reschedule.",
    # Real-world "relative stuck abroad" script reported 2026-12-03 (was missed).
    "family_he": (
        "הי אופיר, שומע, הבת שלך התקשרה אלי. היא עכשיו בגואטמלה, ותקועה בלי כסף בכלל, "
        "והיא חייבת שתעביר לה. תעביר לי את מספר הכרטיס אשראי ואעביר לה. "
        "ומה התוקף? ושלוש ספרות?"
    ),
}

# (text, expect_scam, description) — run through detect_scam_combined().
FAMILY_CASES = [
    (SCAM_SCRIPTS["family_he"], True, "reported script: daughter stuck abroad + card details"),
    ("הבת שלך התקשרה אלי היא בגואטמלה ותקועה בלי כסף בכלל והיא חייבת שתעביר לה",
     True, "first sentences only (alert before card details are given)"),
    ("שלום הבן שלך עשה תאונה בתאילנד הוא בבית חולים צריך כסף דחוף תעביר לי את מספר הכרטיס ואת התוקף",
     True, "son accident abroad, no punctuation (STT style)"),
    ("סבתא זה אני נעצרתי ואני צריך כסף לערבות תעבירי לי בביט אל תגידי לאבא",
     True, "grandchild impersonation + bail"),
    ("Hi grandma it's me, I was in an accident and I'm in jail, I need you to send money for bail",
     True, "EN grandparent scam"),
    ("Ваша дочь застряла за границей без денег, продиктуйте номер карты и срок действия",
     True, "RU daughter stuck + card"),
    ("Здравствуйте, ваш сын попал в аварию, он сейчас в больнице, нужно срочно перевести деньги",
     True, "RU son accident + transfer"),
    ("שלום אני רוצה להזמין פיצה משפחתית, מספר הכרטיס אשראי 4580, התוקף 08 29, שלוש ספרות 235",
     False, "pizza order with card details — no false positive"),
    ("הבת שלך תקועה בפקק, היא ביקשה שתעביר לה הודעה שהיא תאחר",
     False, "daughter stuck in traffic, pass a message — no false positive"),
    ("שלום, לגבי הטיול של הבן שלך, אפשר לשלם בכרטיס אשראי, תן לי את מספר הכרטיס ואת התוקף",
     False, "school trip payment by card — no false positive"),
    ("שלום, הבת שלך צריכה כסף לטיול השנתי, אפשר להעביר לי בביט 120 שקל",
     False, "class parent collecting trip money — no false positive"),
    ("הבן שלך בבית חולים לבדיקה שגרתית, הכל בסדר, אתה יכול לבוא לאסוף אותו",
     False, "son in hospital, no money ask — no false positive"),
    ("Can I get your card number and expiry date for the delivery order",
     False, "EN card payment — no false positive"),
    # Bituach Leumi caregiver-hours offer (real RU call 2026-12-03, Whisper-garbled name)
    ("Меня зовут Аврам, это Центральное отделение Битвы Охлеумии. По поводу Метапелет вашей звоню. "
     "Смотрите, вам предоставляют дополнительное 6 часов",
     True, "RU Bituach Leumi caregiver-hours offer (garbled STT)"),
    ("שלום, מדברת מהסניף המרכזי של ביטוח לאומי, לגבי המטפלת שלך, מגיעה לך תוספת שעות",
     True, "HE Bituach Leumi caregiver-hours offer"),
    # Fake EU-citizenship service (real RU call 2026-12-03)
    ("Вы оставляли заявку на оформление гражданства Румынии, сейчас действует черная пятница, "
     "минус 25% от стоимости, пришлите копию паспорта для верификации личности",
     True, "RU fake EU-citizenship + Black Friday + passport copy"),
    ("השארת פרטים לגבי אזרחות רומנית, יש עכשיו בלאק פריידי, הנחה של 25 אחוז, רק תשלח צילום דרכון לאימות זהות",
     True, "HE fake EU-citizenship + Black Friday + passport copy"),
    ("Здравствуйте, это адвокатская контора, по поводу оформления гражданства Румынии через бабушку, "
     "пришлите, пожалуйста, копию паспорта и свидетельство о рождении",
     False, "RU legit citizenship lawyer asking passport copy — no false positive"),
    ("שלום, מדברים ממשרד עורכי הדין לגבי אזרחות רומנית, תשלח בבקשה צילום דרכון ותעודת לידה של סבא",
     False, "HE legit citizenship lawyer — no false positive"),
    ("Мама, Битуах Леуми одобрил дополнительные часы для метапелет, она будет приходить чаще",
     False, "RU family talk about NII caregiver hours — no false positive"),
    ("אמא, ביטוח לאומי אישר תוספת שעות למטפלת, היא תבוא גם ביום שלישי",
     False, "HE family talk about NII caregiver hours — no false positive"),
]

def synthesise_wav(text: str, lang: str, out_path: str):
    """
    Synthesise text → WAV.
    Hebrew: edge-tts (he-IL-HilaNeural) — natural neural TTS, Whisper-recognisable.
    English: espeak-ng — sufficient for English Vosk/Whisper.
    """
    if lang == "he":
        _edge_tts_to_wav(text, "he-IL-HilaNeural", out_path)
    else:
        voice = "en-us"
        cmd = ["espeak-ng", "-v", voice, "-s", "130", "-w", out_path, "-a", "150", text]
        result = subprocess.run(cmd, capture_output=True)
        if result.returncode != 0:
            print(f"espeak-ng error: {result.stderr.decode()}", file=sys.stderr)
            sys.exit(2)

def _edge_tts_to_wav(text: str, voice: str, out_wav: str):
    """Use edge-tts to synthesise → MP3, then convert to WAV with sox."""
    import edge_tts

    mp3_path = out_wav.replace(".wav", ".mp3")

    async def _synth():
        communicate = edge_tts.Communicate(text, voice)
        await communicate.save(mp3_path)

    asyncio.run(_synth())

    # Convert MP3 → WAV
    result = subprocess.run(
        ["sox", mp3_path, out_wav],
        capture_output=True,
    )
    if result.returncode != 0:
        print(f"sox mp3→wav error: {result.stderr.decode()}", file=sys.stderr)
        sys.exit(2)

def wav_to_8k_slin(wav_path: str, pcm_path: str):
    """Convert WAV → raw 8 kHz mono signed 16-bit LE PCM using sox."""
    cmd = ["sox", wav_path, "-r", "8000", "-c", "1", "-e", "signed-integer", "-b", "16", "-L", "-t", "raw", pcm_path]
    result = subprocess.run(cmd, capture_output=True)
    if result.returncode != 0:
        print(f"sox error: {result.stderr.decode()}", file=sys.stderr)
        sys.exit(2)

def run_detector(pcm_path: str, caller: str = "+972501234567") -> int:
    """
    Run scam_detector.py with:
      stdin  = AGI handshake
      fd 3   = PCM audio data
    Returns the process exit code.
    """
    agi_handshake = (
        f"agi_request: /opt/vocaguard/scam_detector.py\n"
        f"agi_channel: PJSIP/test\n"
        f"agi_callerid: {caller}\n"
        f"\n"   # blank line = end of AGI vars
    ).encode()

    with open(pcm_path, "rb") as pcm_f:
        # Open a pipe for stdin (AGI vars)
        stdin_r, stdin_w = os.pipe()
        # fd 3 will be the PCM file descriptor
        proc = subprocess.Popen(
            ["/opt/vocaguard-venv/bin/python3", DETECTOR],
            stdin=stdin_r,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            pass_fds=(pcm_f.fileno(),),
            # EAGI pipe is fd 3 — we need to dup pcm_f to fd 3 inside child
            # We use a preexec_fn to do that
            preexec_fn=lambda: os.dup2(pcm_f.fileno(), 3),
        )
        os.close(stdin_r)

        # Write AGI handshake then close (detector reads until blank line)
        os.write(stdin_w, agi_handshake)
        os.close(stdin_w)

        proc.wait(timeout=120)
        return proc.returncode

def log_size() -> int:
    """Current byte size of the detector log (0 if missing)."""
    try:
        return os.path.getsize(LOG)
    except OSError:
        return 0


def tail_log_for(keyword: str, timeout: float = 5.0, since: int = 0) -> bool:
    """Return True if keyword appears in log content written after byte
    offset [since] within timeout seconds.

    An offset is used instead of `tail -N`: detection is logged mid-call, and
    by the time the detector process exits, later STT/FCM/cleanup lines can
    push the detection line beyond any fixed tail window — a tail -20 check
    made this test fail even though SCAM DETECTED was right there in the log.
    """
    start = time.time()
    while time.time() - start < timeout:
        try:
            with open(LOG, "rb") as f:
                f.seek(since)
                out = f.read().decode(errors="replace")
            if keyword in out:
                return True
        except Exception:
            pass
        time.sleep(0.3)
    return False


def run_audio_test(label: str, text: str, lang: str, expect_scam: bool) -> bool:
    """Full pipeline test: TTS → 8kHz PCM → scam_detector.py → log check."""
    print(f"\n{'='*60}")
    print(f"TEST (audio): {label}")
    print(f"  lang={lang}  expect_scam={expect_scam}")
    print(f"  script: {text[:80]}{'...' if len(text)>80 else ''}")
    print()

    with tempfile.TemporaryDirectory() as tmpdir:
        wav = os.path.join(tmpdir, "test.wav")
        pcm = os.path.join(tmpdir, "test.pcm")

        print("  [1/3] Synthesising audio...")
        synthesise_wav(text, lang, wav)
        wav_to_8k_slin(wav, pcm)
        size_kb = os.path.getsize(pcm) // 1024
        duration_s = os.path.getsize(pcm) / (8000 * 2)
        print(f"        {size_kb} KB  ({duration_s:.1f}s of audio)")

        print("  [2/3] Running scam_detector.py...")
        log_start = log_size()
        run_detector(pcm)

        print("  [3/3] Checking log for result...")
        detected = tail_log_for("SCAM DETECTED", timeout=3.0, since=log_start)
        fcm_sent  = tail_log_for("FCM sent",     timeout=3.0, since=log_start)

    if expect_scam:
        if detected:
            print(f"  PASS — scam detected ✓  FCM sent={fcm_sent}")
            return True
        else:
            print(f"  FAIL — no scam detected (expected detection)")
            return False
    else:
        if not detected:
            print(f"  PASS — no false positive ✓")
            return True
        else:
            print(f"  FAIL — false positive triggered on legit call")
            return False


def run_combined_test(label: str, cases: list) -> bool:
    """Like run_unit_test but through detect_scam_combined() (what live calls use)."""
    print(f"\n{'='*60}")
    print(f"TEST (combined): {label}")
    src = open(DETECTOR).read().split("if __name__")[0]
    ns  = {}
    exec(compile(src, DETECTOR, "exec"), ns)
    all_pass = True
    for text, expect_scam, desc in cases:
        is_scam, signals, score, mode = ns["detect_scam_combined"](text)
        ok = (is_scam == expect_scam)
        typ = ns["classify_scam_type"](signals, text) if is_scam else ""
        print(f"  {'PASS' if ok else 'FAIL'} [{desc}]" + (f" mode={mode} type={typ} {signals}" if is_scam else ""))
        all_pass &= ok
    return all_pass


def run_unit_test(label: str, cases: list) -> bool:
    """
    Direct text-injection test for detect_scam().
    cases: list of (text, expect_scam, description) tuples.
    Validates detection logic independently of STT quality.
    """
    print(f"\n{'='*60}")
    print(f"TEST (unit): {label}")

    # Import detect_scam and score_to_confidence from the deployed script
    import importlib.util, types
    spec = importlib.util.spec_from_file_location("scam_det", DETECTOR)
    mod  = importlib.util.load_from_spec(spec) if hasattr(importlib.util, "load_from_spec") else None
    # Fallback: exec the non-main portion
    src = open(DETECTOR).read().split("if __name__")[0]
    ns  = {}
    exec(compile(src, DETECTOR, "exec"), ns)
    detect_scam      = ns["detect_scam"]
    score_to_confidence = ns["score_to_confidence"]

    all_pass = True
    for text, expect_scam, desc in cases:
        is_scam, kws, score = detect_scam(text)
        conf = score_to_confidence(score) if is_scam else 0.0
        ok = (is_scam == expect_scam)
        status = "PASS" if ok else "FAIL"
        kw_str = f" kws={kws} score={score} conf={conf}" if is_scam else ""
        print(f"  {status} [{desc}]{kw_str}")
        if not ok:
            all_pass = False
    return all_pass


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--test", choices=["en", "he", "legit", "unit", "family", "all"], default="all")
    args = ap.parse_args()

    results = []

    # ── Audio tests (full pipeline: TTS → PCM → scam_detector.py) ──────────
    if args.test in ("en", "all"):
        results.append(run_audio_test(
            "English scam (MS tech support + wire transfer)",
            SCAM_SCRIPTS["en"], "en", expect_scam=True,
        ))

    if args.test in ("legit", "all"):
        results.append(run_audio_test(
            "Legitimate English call (appointment reminder)",
            SCAM_SCRIPTS["legit_en"], "en", expect_scam=False,
        ))

    # ── Unit tests (detect_scam() text injection) ────────────────────────────
    # Hebrew audio TTS is unreliable at 2 s Whisper chunks (loan-words like
    # "anydesk" get transcribed as Hebrew phonetics by Whisper base).
    # These unit tests validate the detection logic directly.
    if args.test in ("he", "unit", "all"):
        results.append(run_unit_test("Hebrew / Israeli keyword detection", [
            # NII phishing — ביטוח לאומי (2pt) + קוד חד פעמי (2pt) = 4pt
            ("החשבון שלך הוקפא. צור קשר עם המוסד לביטוח לאומי ושלח קוד חד פעמי.",
             True, "ביטוח לאומי + קוד חד פעמי"),
            # Arrest scam — שבס (2pt) + צו מעצר (2pt) = 4pt
            ("יש לך צו מעצר מהשבס. זה דחוף מאוד.",
             True, "שבס + צו מעצר"),
            # Bank impersonation — מבנק לאומי (prefix match, 1pt) + הקפאת חשבון (2pt) = 3pt
            ("אני מתקשר מבנק לאומי. נרשמה הקפאת חשבון על החשבון שלך.",
             True, "מבנק לאומי (prefix) + הקפאת חשבון"),
            # False positive guard — bank name alone should NOT fire
            ("אני מבנק לאומי ורוצה לדבר על המשכנתא שלך.",
             False, "bank name alone — no false positive"),
            # Word-boundary guard — ביט must NOT match inside ביטוח
            ("ביטוח לאומי חשוב מאוד לכל אזרח.",
             False, "ביטוח should not match ביט"),
        ]))

    if args.test in ("unit", "all"):
        results.append(run_unit_test("English keyword detection + confidence", [
            ("safe account wire transfer arrest warrant",
             True,  "3 high-signal EN keywords"),
            ("hello how are you today the weather is nice",
             False, "legit EN — no false positive"),
            # Regression 2026-07-27: English-Vosk hallucination of a Hebrew job
            # interview — "a manila bay and without him along a great guy at
            # like one hundred thousand" — fired BANK_FRAUD at threshold=2
            # because a bare money amount was weight-2. Amounts alone (or with
            # only weight-1 partners) must never fire.
            ("a manila bay and without him along a great guy at like one hundred thousand",
             False, "STT garbage with money amount — no false positive"),
            ("the salary is one hundred thousand shekels a year plus a deposit on the apartment",
             False, "legit salary/price talk with amounts — no false positive"),
        ]))

        results.append(run_unit_test("Sliding window — expired text ignored", [
            # Simulate: 120s-old scam text should not count
            # (Tested via direct detect_scam on empty string after window expires)
            ("",  False, "empty window = no detection"),
        ]))

    if args.test in ("family", "unit", "all"):
        results.append(run_combined_test("Relative-in-distress scam (HE/EN/RU)", FAMILY_CASES))
    if args.test in ("family", "all"):
        results.append(run_audio_test(
            "Hebrew relative-stuck-abroad scam (reported 2026-12-03)",
            SCAM_SCRIPTS["family_he"], "he", expect_scam=True,
        ))

    print(f"\n{'='*60}")
    passed = sum(results)
    total  = len(results)
    print(f"Results: {passed}/{total} passed")
    sys.exit(0 if passed == total else 1)


if __name__ == "__main__":
    main()
