#!/usr/bin/env python3
"""Replay pinned public Mandarin fixtures locally with the Android recognizer settings.

Setup: python -m pip install sherpa-onnx==1.13.8 numpy==2.5.5
Run: python tools/verify-chinese-audio.py --audio-dir /path/to/test_wavs --output /path/to/result.json

No audio is uploaded. --download-samples fetches only the three public, checksum-pinned
fixtures. Model files are the verified assets downloaded by the Android build.
This checks the native recognition configuration on the host, not the Android audio
capture, camera concurrency, UI, or Bluetooth path. It does not measure accuracy.
"""

from __future__ import annotations

import argparse
import hashlib
import importlib.metadata
import json
import platform
import re
import sys
import time
import urllib.request
import wave
from pathlib import Path

import numpy as np
import sherpa_onnx


REVISION = "204ad334e2e683fd295359930cc16fc0432a23ac"
MODEL_URL = "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-zh-14M-2023-02-23"
BASE_URL = f"{MODEL_URL}/resolve/{REVISION}"
MODEL_SHA256 = {
    "encoder.int8.onnx": "1c556ea57cec304e55ec4b72e52c1cc098bb01476ed7d90f3de939fe126487b1",
    "decoder.onnx": "5ee0f03a2768ff1d5c83ef3a493243c7935d316cd41280037b14783a3467cc78",
    "joiner.int8.onnx": "a7cf9d82757bdcf786059454495a9ca95e4bd7347f72473fc08d794475c36169",
    "tokens.txt": "8b294db9045d6e5f94647f4c1eec1af4da143a75053c399611444b378ff966ac",
}
SAMPLE_SHA256 = {
    "0.wav": "668bf8df51a10027b84d5d8816a1ce11ae93545538dc05cfe2aa6811d399c250",
    "1.wav": "30edbabea84ca4c076f5b43bb44495f436f6711319c32a200d3fc5c67c1fee1d",
    "8k.wav": "0ed3bddacf0a23477d2b3c07ff9c24ad9c1fc3b31cdd47cb0773441e8e045cde",
}
# Official model documentation prints this result for test_wavs/0.wav. The other
# fixtures have no supplied transcript: their off-mode result is used only to
# construct controlled script hints, never as accuracy ground truth.
OFFICIAL_SCRIPT = {"0.wav": "对我做了介绍那么我想说的是大家如果对我的研究感兴趣"}
DOCUMENTATION_URL = "https://k2-fsa.github.io/sherpa/onnx/pretrained_models/online-transducer/zipformer-transducer-models.html"
COMMAND_SOURCE = Path(__file__).resolve().parents[1] / "app/src/main/java/com/olerast/suflyor/script/ChineseVoiceCommands.kt"
MODES = ("off", "commands_only", "script_and_commands")


def command_definition() -> tuple[str, tuple[str, ...]]:
    """Use the app's canonical wake phrase/actions; fail if their source structure changes."""
    source = COMMAND_SOURCE.read_text(encoding="utf-8")
    wake = re.search(r'\bconst val WAKE_PHRASE\s*=\s*"([^"\\]+)"', source)
    action_list = re.search(r'\bprivate val actions\s*=\s*listOf\s*\((.*?)\)', source, re.DOTALL)
    if not wake or not action_list:
        raise ValueError("Cannot read the app's Chinese voice command definition")
    phrase = wake.group(1)
    actions = tuple(re.findall(r'"([^"\\]+)"', action_list.group(1)))
    if not actions or not all(re.fullmatch(r"[\u3400-\u9fff]+", value) for value in (phrase, *actions)):
        raise ValueError("Expected literal Han-only wake phrase and actions")
    return phrase, tuple(phrase + action for action in actions)


WAKE_PHRASE, RESTART_PHRASES = command_definition()


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def verify_files(directory: Path, expected: dict[str, str]) -> dict[str, dict]:
    result = {}
    for name, checksum in expected.items():
        path = directory / name
        actual = sha256(path)
        if actual != checksum:
            raise ValueError(f"Checksum mismatch: {path}; expected {checksum}; got {actual}")
        result[name] = {"sha256": actual, "bytes": path.stat().st_size}
    return result


def download_samples(directory: Path) -> None:
    directory.mkdir(parents=True, exist_ok=True)
    for name, checksum in SAMPLE_SHA256.items():
        path = directory / name
        if path.is_file() and sha256(path) == checksum:
            continue
        with urllib.request.urlopen(f"{BASE_URL}/test_wavs/{name}", timeout=60) as response:
            data = response.read()
        if hashlib.sha256(data).hexdigest() != checksum:
            raise ValueError(f"Downloaded fixture checksum mismatch: {name}")
        path.write_bytes(data)


def read_wave(path: Path) -> tuple[np.ndarray, int, int]:
    with wave.open(str(path)) as wav:
        if wav.getsampwidth() != 2 or wav.getcomptype() != "NONE":
            raise ValueError(f"Expected uncompressed 16-bit PCM: {path}")
        channels = wav.getnchannels()
        sample_rate = wav.getframerate()
        pcm = np.frombuffer(wav.readframes(wav.getnframes()), dtype="<i2")
    # The Android benchmark also averages channels and lets sherpa resample.
    samples = pcm.reshape(-1, channels).astype(np.float32).mean(axis=1) / 32768.0
    return samples, sample_rate, channels


def script_phrases(text: str) -> list[str]:
    """Equivalent 2–4 character hints for the plain-Han fixture scripts only."""
    found: dict[str, None] = {}
    for run in re.findall(r"[\u3400-\u4dbf\u4e00-\u9fff]+", text):
        for start in range(len(run)):
            for length in range(2, 5):
                if start + length <= len(run):
                    found.setdefault(run[start:start + length], None)
                if len(found) >= 1500:
                    return list(found)
    return list(found)


def hotwords_for(mode: str, script: str) -> str:
    if mode == "off":
        return ""
    commands = (*RESTART_PHRASES, WAKE_PHRASE)
    phrases = script_phrases(script) if mode == "script_and_commands" else []
    # Match recognitionHotwords() in SherpaAsr.kt, including per-command scores.
    return "/".join([phrase for phrase in phrases if phrase not in commands] +
                    [f"{command} :3.0" for command in commands])


def replay(model_dir: Path, wav_path: Path, mode: str, script: str) -> dict:
    samples, rate, channels = read_wave(wav_path)
    hotwords = hotwords_for(mode, script)
    # With both toggles off Android uses greedy decoding; with either toggle on
    # it uses modified beam search with cjkchar encoding. Preserve that control.
    config = {
        "tokens": str(model_dir / "tokens.txt"),
        "encoder": str(model_dir / "encoder.int8.onnx"),
        "decoder": str(model_dir / "decoder.onnx"),
        "joiner": str(model_dir / "joiner.int8.onnx"),
        "num_threads": 2,
        "sample_rate": 16000,
        "feature_dim": 80,
        "enable_endpoint_detection": True,
        "rule1_min_trailing_silence": 2.0,
        "rule2_min_trailing_silence": 0.8,
        "rule3_min_utterance_length": 12.0,
        "decoding_method": "modified_beam_search" if hotwords else "greedy_search",
        "max_active_paths": 4,
        "hotwords_score": 1.5,
        "model_type": "zipformer",
        "modeling_unit": "cjkchar" if hotwords else "",
        "provider": "cpu",
    }
    started = time.perf_counter()
    recognizer = sherpa_onnx.OnlineRecognizer.from_transducer(**config)
    stream = recognizer.create_stream(hotwords) if hotwords else recognizer.create_stream()
    load_seconds = time.perf_counter() - started
    events: list[dict] = []
    finals: list[str] = []
    last_text = ""
    endpoint_count = 0
    chunk_size = max(1, rate // 10)

    def accept(chunk: np.ndarray, audio_time: float, silence: bool) -> None:
        nonlocal last_text, endpoint_count
        stream.accept_waveform(rate, chunk)
        while recognizer.is_ready(stream):
            recognizer.decode_stream(stream)
        raw = json.loads(recognizer.get_result_as_json_string(stream))
        text = raw.get("text", "").strip()
        is_final = recognizer.is_endpoint(stream)
        changed = text != last_text
        # This is the same public update contract as SherpaAsr.accept().
        if text and (changed or is_final):
            events.append({"audio_seconds": round(audio_time, 6), "is_final": is_final,
                           "text": text, "silence_tail": silence, "native_result": raw})
        if is_final:
            endpoint_count += 1
            if text:
                finals.append(text)
            recognizer.reset(stream)
            last_text = ""
        else:
            last_text = text

    decode_started = time.perf_counter()
    for start in range(0, len(samples), chunk_size):
        end = min(start + chunk_size, len(samples))
        accept(samples[start:end], end / rate, False)
    audio_decode_seconds = time.perf_counter() - decode_started
    audio_seconds = len(samples) / rate
    # Mirror AsrBench: no synthetic input_finished; 1.5 seconds of silence closes
    # the utterance through the same endpoint detector used during live capture.
    for index in range(15):
        accept(np.zeros(chunk_size, dtype=np.float32), audio_seconds + (index + 1) * chunk_size / rate, True)
    total_decode_seconds = time.perf_counter() - decode_started
    return {
        "sample": wav_path.name, "mode": mode, "sample_rate": rate, "channels": channels,
        "audio_seconds": audio_seconds, "config": config, "hotwords": hotwords,
        "script_hint_text": script if mode == "script_and_commands" else "",
        "load_seconds": load_seconds, "audio_decode_seconds": audio_decode_seconds,
        "total_decode_seconds_with_silence": total_decode_seconds,
        "host_realtime_factor": audio_decode_seconds / audio_seconds,
        "endpoint_count": endpoint_count, "text": "".join(finals) + last_text,
        "events": events,
    }


def main() -> None:
    root = Path(__file__).resolve().parents[1]
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--model-dir", type=Path, default=root / "app/src/main/assets/asr-zh")
    parser.add_argument("--audio-dir", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--download-samples", action="store_true")
    parser.add_argument("--script-dir", type=Path, help="Optional 0.txt / 1.txt / 8k.txt script hints.")
    args = parser.parse_args()
    if sherpa_onnx.__version__ != "1.13.8":
        raise RuntimeError(f"Use sherpa-onnx==1.13.8; installed {sherpa_onnx.__version__}")
    if args.download_samples:
        download_samples(args.audio_dir)
    report = {
        "schema": 1, "scope": "host offline native recognition only; not Android device acceptance or accuracy measurement",
        "model_source": MODEL_URL, "model_revision": REVISION, "documentation": DOCUMENTATION_URL,
        "runtime": {"python": sys.version, "sherpa_onnx": sherpa_onnx.__version__,
                    "numpy": importlib.metadata.version("numpy"), "platform": platform.platform()},
        "models": verify_files(args.model_dir, MODEL_SHA256),
        "samples": verify_files(args.audio_dir, SAMPLE_SHA256),
        "script_sources": {}, "runs": [],
    }
    source = root / "app/src/main/java/com/olerast/suflyor/speech/SherpaAsr.kt"
    report["android_speech_source_sha256"] = sha256(source)
    report["android_command_source_sha256"] = sha256(COMMAND_SOURCE)
    for name in SAMPLE_SHA256:
        baseline = replay(args.model_dir, args.audio_dir / name, "off", "")
        report["runs"].append(baseline)
        transcript = args.script_dir / f"{Path(name).stem}.txt" if args.script_dir else None
        if transcript and transcript.is_file():
            script = transcript.read_text(encoding="utf-8").strip()
            source_note = f"supplied manuscript: {transcript.name}"
        elif name in OFFICIAL_SCRIPT:
            script = OFFICIAL_SCRIPT[name]
            source_note = "published official model example output; not independently transcribed"
        else:
            script = baseline["text"]
            source_note = "off-mode observed transcript used only for controlled hotword configuration; not ground truth"
        report["script_sources"][name] = {"text": script, "source": source_note}
        for mode in MODES[1:]:
            report["runs"].append(replay(args.model_dir, args.audio_dir / name, mode, script))
        # Save after every fixture, preserving completed evidence if a later native
        # operation fails. A complete run has nine entries.
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        for run in report["runs"][-3:]:
            print(json.dumps({key: run[key] for key in ("sample", "mode", "text", "load_seconds", "audio_decode_seconds", "endpoint_count")}, ensure_ascii=False), flush=True)
    print(f"Saved {len(report['runs'])} runs to {args.output}")


if __name__ == "__main__":
    main()
