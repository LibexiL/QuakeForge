"""Audio cues: a distinct built-in tone per magnitude tier (generated at
runtime, so nothing to ship), optional custom sound files, and spoken
announcements through the system text-to-speech engine."""
from __future__ import annotations

import logging
import math
import os
import struct
import wave
from pathlib import Path

from PySide6.QtCore import QObject, QTimer, QUrl

from ..core.model import TIERS
from .settings import Settings, data_dir

log = logging.getLogger(__name__)
RATE = 44_100
SOUND_VERSION = 2


def _tone(freq_fn, dur: float, vol: float = 0.6) -> list[float]:
    n = int(RATE * dur)
    out, phase = [], 0.0
    attack = int(RATE * 0.01)
    for i in range(n):
        f = freq_fn(i / RATE)
        phase += 2 * math.pi * f / RATE
        env = min(1.0, i / attack, (n - i) / attack) if attack else 1.0
        out.append(vol * env * (math.sin(phase) + 0.25 * math.sin(2 * phase)) / 1.25)
    return out


def _silence(d: float) -> list[float]:
    return [0.0] * int(RATE * d)


def _build(tier: str) -> list[float]:
    if tier == "minor":
        return _tone(lambda t: 880, 0.14, 0.35)
    if tier == "light":
        return _tone(lambda t: 880, 0.13, 0.5) + _silence(0.08) + _tone(lambda t: 880, 0.13, 0.5)
    if tier == "moderate":
        s: list[float] = []
        for f in (660, 880, 1100):
            s += _tone(lambda t, f=f: f, 0.15, 0.6) + _silence(0.06)
        return s
    if tier == "strong":
        s = []
        for i in range(6):
            f = 960 if i % 2 == 0 else 720
            s += _tone(lambda t, f=f: f, 0.2, 0.8) + _silence(0.04)
        return s
    # major: two rising/falling siren sweeps
    def sweep(t: float) -> float:
        x = (t % 1.5) / 1.5
        return 600 + 800 * (x * 2 if x < 0.5 else (1 - x) * 2)
    return _tone(sweep, 3.0, 0.9)


def builtin_sound_path(tier: str) -> Path:
    d = data_dir() / "sounds"
    d.mkdir(parents=True, exist_ok=True)
    p = d / f"{tier}_v{SOUND_VERSION}.wav"
    if not p.exists():
        samples = _build(tier)
        with wave.open(str(p), "wb") as w:
            w.setnchannels(1)
            w.setsampwidth(2)
            w.setframerate(RATE)
            w.writeframes(b"".join(struct.pack("<h", int(max(-1, min(1, x)) * 32000))
                                   for x in samples))
    return p


def _choose_tts_engine(engines: list[str]) -> str | None:
    """Pick a real engine. Some plugins (e.g. speechd without the
    speech-dispatcher daemon installed) crash on construction, so only use
    them when their backend is actually present."""
    import shutil
    import sys
    if sys.platform == "win32":
        order = ["winrt", "sapi"]
    elif sys.platform == "darwin":
        order = ["darwin", "macos"]
    else:
        order = ["speechd", "flite"] if shutil.which("speech-dispatcher") else ["flite"]
    for e in order:
        if e in engines:
            return e
    return None


class AudioManager(QObject):
    def __init__(self, settings: Settings, parent=None) -> None:
        super().__init__(parent)
        self.s = settings
        self.muted_until = 0
        self.player = None
        self.output = None
        self.tts = None
        self._pending_speech = ""
        self._loops_left = 0
        self._speech_timer = QTimer(self)
        self._speech_timer.setSingleShot(True)
        self._speech_timer.timeout.connect(self._flush_speech)
        no_audio = bool(os.environ.get("QF_NO_AUDIO"))   # escape hatch for broken audio stacks
        try:
            if no_audio:
                raise RuntimeError("audio disabled by QF_NO_AUDIO")
            from PySide6.QtMultimedia import QAudioOutput, QMediaPlayer
            self.output = QAudioOutput(self)
            self.player = QMediaPlayer(self)
            self.player.setAudioOutput(self.output)
            self.player.mediaStatusChanged.connect(self._on_status)
        except Exception:  # noqa: BLE001
            log.warning("QtMultimedia unavailable; sounds disabled", exc_info=True)
        try:
            if no_audio:
                raise RuntimeError("audio disabled by QF_NO_AUDIO")
            from PySide6.QtTextToSpeech import QTextToSpeech
            engine = _choose_tts_engine(QTextToSpeech.availableEngines())
            if engine:
                self.tts = QTextToSpeech(engine, self)
                log.info("Text-to-speech engine: %s", engine)
            else:
                log.warning("No usable text-to-speech engine found")
        except Exception:  # noqa: BLE001
            log.warning("Text-to-speech unavailable", exc_info=True)
        for t in TIERS:
            try:
                builtin_sound_path(t)
            except Exception:  # noqa: BLE001
                log.exception("Could not generate %s tone", t)
        self.apply_settings()

    def apply_settings(self) -> None:
        if self.output is not None:
            self.output.setVolume(max(0, min(100, self.s.volume)) / 100.0)
        if self.tts is not None:
            try:
                self.tts.setRate(max(-1.0, min(1.0, float(self.s.tts_rate))))
                self.tts.setVolume(max(0, min(100, self.s.volume)) / 100.0)
                if self.s.tts_voice:
                    for v in self.tts.availableVoices():
                        if v.name() == self.s.tts_voice:
                            self.tts.setVoice(v)
                            break
            except Exception:  # noqa: BLE001
                log.exception("TTS settings failed")

    def voices(self) -> list[str]:
        if self.tts is None:
            return []
        try:
            return [v.name() for v in self.tts.availableVoices()]
        except Exception:  # noqa: BLE001
            return []

    def sound_for(self, tier: str) -> Path | None:
        choice = self.s.tier_sounds.get(tier, "builtin")
        if choice == "none":
            return None
        if choice and choice != "builtin":
            p = Path(choice)
            if p.exists():
                return p
        return builtin_sound_path(tier)

    def play_tier(self, tier: str, force: bool = False) -> bool:
        if self.player is None:
            return False
        if not force and not self.s.sounds_enabled:
            return False
        p = self.sound_for(tier)
        if p is None:
            return False
        try:
            self.player.stop()
            self.player.setSource(QUrl.fromLocalFile(str(p)))
            self._loops_left = max(1, int(self.s.repeat_major)) - 1 if tier == "major" else 0
            self.player.play()
            return True
        except Exception:  # noqa: BLE001
            log.exception("Playing sound failed")
            return False

    def _on_status(self, st) -> None:
        from PySide6.QtMultimedia import QMediaPlayer
        if st == QMediaPlayer.MediaStatus.EndOfMedia:
            if self._loops_left > 0:
                self._loops_left -= 1
                self.player.setPosition(0)
                self.player.play()
            else:
                self._flush_speech()
        elif st == QMediaPlayer.MediaStatus.InvalidMedia:
            self._flush_speech()

    def speak(self, text: str, after_sound: bool) -> None:
        if self.tts is None or not text:
            return
        if after_sound:
            self._pending_speech = text
            self._speech_timer.start(12_000)   # safety net if end-of-media never arrives
        else:
            self._pending_speech = text
            self._flush_speech()

    def _flush_speech(self) -> None:
        self._speech_timer.stop()
        t, self._pending_speech = self._pending_speech, ""
        if t and self.tts is not None:
            try:
                self.tts.say(t)
            except Exception:  # noqa: BLE001
                log.exception("TTS failed")

    def stop(self) -> None:
        try:
            if self.player is not None:
                self.player.stop()
            if self.tts is not None:
                self.tts.stop()
        except Exception:  # noqa: BLE001
            pass
        self._pending_speech = ""
        self._loops_left = 0
